import Foundation

func runCapabilityNegotiationTests() {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("protocol/capability-v1")
    func data(_ name: String) -> Data { var d = try! Data(contentsOf: root.appendingPathComponent(name + ".json")); if d.last == 10 { d.removeLast() }; return d }
    let baselineData = data("baseline"), baseline = try! CapabilityManifest.parse(baselineData)
    check(try! baseline.canonicalData() == baselineData, "Swift capability manifest canonicalizes to shared bytes")
    let old = try! CapabilityManifest.parse(data("text-only"))
    let negotiated = try! CapabilityNegotiator.negotiate(local: baseline, remote: old)
    check(negotiated.contentTypes == ["text", "otp"] && !negotiated.supports("file"), "optional capabilities safely intersect")
    check(!negotiated.supports("cloudWake") && !negotiated.supports("largeFile"), "background and large-file support require both peers")
    let futureOptional = try! CapabilityManifest.parse(data("future-optional"))
    check((try? CapabilityNegotiator.negotiate(local: baseline, remote: futureOptional)) != nil, "future optional fields are ignored")
    let futureRequired = try! CapabilityManifest.parse(data("future-required"))
    do { _ = try CapabilityNegotiator.negotiate(local: baseline, remote: futureRequired); check(false, "unknown required capability rejected") }
    catch { check(error as? CapabilityError == .unknownRequiredCapability, "unknown required capability fails closed") }
    for downgraded in [CapabilityManifest(appVersion: baseline.appVersion, contentTypes: baseline.contentTypes, features: baseline.features, limits: baseline.limits, platform: baseline.platform, protocolVersion: 1, requiredCapabilities: baseline.requiredCapabilities, schemaVersion: baseline.schemaVersion, security: baseline.security, transports: baseline.transports), CapabilityManifest(appVersion: baseline.appVersion, contentTypes: baseline.contentTypes, features: baseline.features, limits: baseline.limits, platform: baseline.platform, protocolVersion: 2, requiredCapabilities: baseline.requiredCapabilities, schemaVersion: baseline.schemaVersion, security: baseline.security.subtracting(["replayProtection"]), transports: baseline.transports)] {
        check((try? CapabilityNegotiator.negotiate(local: baseline, remote: downgraded)) == nil, "security downgrade fails")
    }
    check(negotiated.contentTypes.isSubset(of: baseline.contentTypes) && negotiated.contentTypes.isSubset(of: old.contentTypes), "negotiated capabilities are subsets of both peers")
    check(PeerCapabilityStore.shared.capabilities(for: "a") == nil, "unauthenticated peer has no capability authority")
    PeerCapabilityStore.shared.acceptAuthenticated(peerID: "a", remoteAppVersion: "1", value: negotiated)
    check(PeerCapabilityStore.shared.capabilities(for: "a") != nil && PeerCapabilityStore.shared.capabilities(for: "b") == nil, "cache is peer-bound")
    PeerCapabilityStore.shared.invalidate(); check(PeerCapabilityStore.shared.negotiated == nil, "revocation clears capabilities")
}
