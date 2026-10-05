import Foundation
import Combine

nonisolated struct CapabilityManifest: Codable, Equatable {
    struct Limits: Codable, Equatable { let maxChunkSize: Int; let maxConcurrentTransfers: Int; let maxFileSize: Int64; let maxFrameSize: Int64 }
    let appVersion: String; let contentTypes: Set<String>; let features: Set<String>; let limits: Limits
    let platform: String; let protocolVersion: Int; let requiredCapabilities: Set<String>
    let schemaVersion: Int; let security: Set<String>; let transports: Set<String>

    static let mandatory: Set<String> = ["security.authenticatedSetup", "security.bleV2Required", "security.replayProtection", "security.tcpV2Required"]
    static func local(appVersion: String) -> Self {
        .init(appVersion: appVersion, contentTypes: ["file", "image", "largeFile", "otp", "text"],
              features: ["backgroundWake", "clipboardHistory", "semanticOtp", "shareExtension", "transferReceipts"],
              limits: .init(maxChunkSize: TcpFrameProtocol.maxChunkSize, maxConcurrentTransfers: 1,
                            maxFileSize: TcpFrameProtocol.maxTotalSize, maxFrameSize: TcpFrameProtocol.maxInMemoryTotalSize),
              platform: "macos", protocolVersion: 2, requiredCapabilities: mandatory, schemaVersion: 1,
              security: ["authenticatedSetup", "bleV2Required", "replayProtection", "tcpV2Required"],
              transports: ["bleControl", "cloudWake", "tcpV2"])
    }
    func canonicalData() throws -> Data {
        let object: [String: Any] = [
            "appVersion": appVersion, "contentTypes": contentTypes.sorted(), "features": features.sorted(),
            "limits": ["maxChunkSize": limits.maxChunkSize, "maxConcurrentTransfers": limits.maxConcurrentTransfers,
                       "maxFileSize": limits.maxFileSize, "maxFrameSize": limits.maxFrameSize],
            "platform": platform, "protocolVersion": protocolVersion,
            "requiredCapabilities": requiredCapabilities.sorted(), "schemaVersion": schemaVersion,
            "security": security.sorted(), "transports": transports.sorted()
        ]
        return try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
    }
    static func parse(_ data: Data) throws -> Self { guard !data.isEmpty, data.count <= TcpFrameProtocol.maxNameLength else { throw CapabilityError.malformed }; return try JSONDecoder().decode(Self.self, from: data) }
}

nonisolated struct NegotiatedCapabilities: Equatable {
    let transports, contentTypes, features: Set<String>; let maxFrameSize: Int64; let maxChunkSize: Int
    let maxFileSize: Int64; let maxConcurrentTransfers: Int
    func supports(_ name: String) -> Bool { transports.contains(name) || contentTypes.contains(name) || features.contains(name) }
}
nonisolated enum CapabilityError: Error, Equatable { case malformed, protocolUpdateRequired, unknownRequiredCapability, mandatorySecurityMismatch }
nonisolated enum CapabilityNegotiator {
    static func negotiate(local: CapabilityManifest, remote: CapabilityManifest) throws -> NegotiatedCapabilities {
        guard local.protocolVersion == 2, remote.protocolVersion == 2 else { throw CapabilityError.protocolUpdateRequired }
        guard local.requiredCapabilities.union(remote.requiredCapabilities).isSubset(of: CapabilityManifest.mandatory) else { throw CapabilityError.unknownRequiredCapability }
        guard local.requiredCapabilities.allSatisfy({ requirement($0, in: remote) }), remote.requiredCapabilities.allSatisfy({ requirement($0, in: local) }) else { throw CapabilityError.mandatorySecurityMismatch }
        return .init(transports: local.transports.intersection(remote.transports), contentTypes: local.contentTypes.intersection(remote.contentTypes), features: local.features.intersection(remote.features), maxFrameSize: min(local.limits.maxFrameSize, remote.limits.maxFrameSize), maxChunkSize: min(local.limits.maxChunkSize, remote.limits.maxChunkSize), maxFileSize: min(local.limits.maxFileSize, remote.limits.maxFileSize), maxConcurrentTransfers: min(local.limits.maxConcurrentTransfers, remote.limits.maxConcurrentTransfers))
    }
    private static func requirement(_ name: String, in m: CapabilityManifest) -> Bool {
        switch name {
        case "security.tcpV2Required": m.security.contains("tcpV2Required") && m.transports.contains("tcpV2")
        case "security.bleV2Required": m.security.contains("bleV2Required") && m.transports.contains("bleControl")
        case "security.replayProtection": m.security.contains("replayProtection")
        case "security.authenticatedSetup": m.security.contains("authenticatedSetup")
        default: false
        }
    }
}

@MainActor final class PeerCapabilityStore: ObservableObject {
    static let shared = PeerCapabilityStore(); @Published private(set) var negotiated: NegotiatedCapabilities?
    private var peerID: String?; private var peerVersion: String?
    func acceptAuthenticated(peerID: String, remoteAppVersion: String, value: NegotiatedCapabilities) {
        self.peerID = peerID; peerVersion = remoteAppVersion; negotiated = value
        // Capability flags and limits only; never the peer identity or app version string.
        CrossivaLog.emit(.capabilityNegotiated, ("tcpV2", .of(value.supports("tcpV2"))), ("otp", .of(value.supports("otp"))),
                         ("largeFile", .of(value.supports("largeFile"))), ("cloudWake", .of(value.supports("cloudWake"))),
                         ("maxChunk", .of(value.maxChunkSize)), ("maxFile", .of(value.maxFileSize)))
    }
    func capabilities(for peerID: String) -> NegotiatedCapabilities? { self.peerID == peerID ? negotiated : nil }
    func invalidate() { peerID = nil; peerVersion = nil; negotiated = nil }
}
