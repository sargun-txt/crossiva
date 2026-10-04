import Foundation

func runBLEDeviceIdentityTests() {
    let name = "Sargundeeps-MacBook-Pro"
    check(BLEDeviceIdentity.resolvedName(computerName: name, localizedName: "Other", hostName: "host.local") == name,
          "BLE identity prefers human-readable computer name")
    check(BLEDeviceIdentity.resolvedName(computerName: " ", localizedName: name, hostName: "host.local") == name,
          "BLE identity falls back to localized system name")
    check(BLEDeviceIdentity.resolvedName(computerName: nil, localizedName: nil, hostName: name) == name,
          "BLE identity uses hostname instead of product placeholder")
    let unicode = BLEDeviceIdentity.resolvedName(computerName: String(repeating: "🖥", count: 40), localizedName: nil, hostName: name)
    check(!unicode.isEmpty && unicode.utf8.count <= 60, "BLE UTF-8 name respects existing byte limit")
    check(String(data: Data(unicode.utf8), encoding: .utf8) == unicode, "BLE name remains valid UTF-8")
    check(!BLEDeviceIdentity.canAdvertise(serviceReady: true, payloadLength: 0),
          "BLE does not advertise before DeviceName value is available")
    check(!BLEDeviceIdentity.canAdvertise(serviceReady: true, payloadLength: 0),
          "BLE does not advertise empty DeviceName payload")
    check(!BLEDeviceIdentity.canAdvertise(serviceReady: false, payloadLength: 100),
          "BLE requires service registration")
    let payload = try! BleControlProtocol.encode(type: .deviceInfo,
        fields: [.name: BleControlProtocol.utf8(name), .port: BleControlProtocol.u16(63428)],
        messageId: BleControlProtocol.newMessageId(), timestampMs: 1_000, authKey: nil)
    check(BLEDeviceIdentity.canAdvertise(serviceReady: true, payloadLength: Data(name.utf8).count),
          "BLE public identity can advertise without TCP readiness")
    check(BleControlProtocol.unverifiedDisplayName(payload) == name,
          "DeviceName payload decodes to the same resolved advertised name")
}
