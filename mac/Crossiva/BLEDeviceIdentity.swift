import Foundation

enum BLEDeviceIdentity {
    static func resolvedName(computerName: String?, localizedName: String?, hostName: String) -> String {
        var name = [computerName, localizedName, hostName].compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
            .first { !$0.isEmpty } ?? "Mac"
        while name.utf8.count > 60 { name.removeLast() }
        return name.isEmpty ? "Mac" : name
    }
    static func canAdvertise(serviceReady: Bool, payloadLength: Int) -> Bool {
        serviceReady && payloadLength > 0
    }
}
