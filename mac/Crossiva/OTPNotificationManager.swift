


import Foundation
import FirebaseFirestore
import AppKit
import Combine
import CryptoKit

// Purpose: Protocol for OTP notification delegate
// Responsibilities: Defines required properties for OTP notification handling
// Usage: Implemented by AppDelegate to provide status item reference
protocol OTPNotificationDelegate: AnyObject {
    var statusItem: NSStatusItem? { get }
}


// Purpose: Coordinator component that centralizes state, integration calls, and orchestration.
// Responsibilities: Encapsulates otpnotification manager behavior for this feature area.
// Usage: Start here to understand how this file contributes to app-level flow.
class OTPNotificationManager: ObservableObject {
    static let shared = OTPNotificationManager()
    private var listener: ListenerRegistration?
    @Published var lastOTPCode: String? = nil
    @Published var showOTPIndicator = false
    private var lastOTPTime: Date?
    private let deliveryLedger = OTPDeliveryLedger(file:
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("com.singheverything.crossiva/otp-delivery-ledger.json"))
    private var listenerGeneration = UUID()


    weak var delegate: OTPNotificationDelegate?


    private var currentBubbleWindow: OTPBubbleWindow?


    private var sharedSecretHex: String? {
        return KeychainHelper.getEncryptionKey()
    }


    var hasRecentOTP: Bool {
        guard let lastTime = lastOTPTime, lastOTPCode != nil else { return false }
        return Date().timeIntervalSince(lastTime) < 60
    }


    // Purpose: Initializes the type with required runtime state.
    // Parameters: No parameters.
    // Returns: New initialized instance.
    // Notes: Keep initialization lightweight and defer heavy work when possible.
    private init() {}


    // Purpose: Starts listening flow and required listeners.
    // Parameters: retryCount.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    func startListening(retryCount: Int = 0) {
        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else {
            stopListening()
            return
        }

        guard let pairingId = PairingManager.shared.pairingId else {
            if retryCount < 5 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
                    self?.startListening(retryCount: retryCount + 1)
                }
            }
            return
        }

        // Firestore rules require a member identity; never listen without one.
        guard FirebaseManager.shared.isAuthenticated else {
            FirebaseManager.shared.withAuthenticatedUid { [weak self] result in
                let delay: Double = (try? result.get()) != nil ? 0 : 10
                DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                    guard FirebaseManager.shared.isAuthenticated || retryCount < 5 else { return }
                    self?.startListening(retryCount: retryCount + 1)
                }
            }
            return
        }

        listener?.remove()
        listenerGeneration = UUID()
        let generation = listenerGeneration
        let projectID = FirebaseManager.shared.app.options.projectID ?? ""

        listener = FirebaseManager.shared.db
            .collection("notifications")
            .whereField("pairingId", isEqualTo: pairingId)
            .whereField("type", isEqualTo: "OTP_NOTIFICATION")
            .addSnapshotListener { [weak self] snapshot, error in
                guard let self = self else { return }

                if let error {
                    if PairingManager.shared.handleCloudPermissionError(error) { return }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 5.0) { [weak self] in
                        guard self?.listenerGeneration == generation else { return }
                        self?.startListening(retryCount: 0)
                    }
                    return
                }

                guard let documents = snapshot?.documents else { return }

                // Check user preference
                let syncOTPs = UserDefaults.standard.object(forKey: "syncOTPs") as? Bool ?? true
                guard syncOTPs else { return }

                // Snapshot order is unspecified. Never iterate recent history into the
                // clipboard: an older document could overwrite the current OTP.
                DispatchQueue.main.async {
                    guard self.listenerGeneration == generation,
                          UserDefaults.standard.bool(forKey: "syncOTPs") ||
                          UserDefaults.standard.object(forKey: "syncOTPs") == nil else { return }
#if DEBUG
                    let cycle = UUID().uuidString
                    let now = Date()
                    for document in documents {
                        let fields = document.data()
                        let timestamp = (fields["timestamp"] as? Timestamp)?.dateValue()
                        let identity = OTPDeliveryLedger.identity(project: projectID, pairing: pairingId,
                            document: document.reference.path)
                        let encoded = fields["encryptedOTP"] as? String
                        let decoded = encoded.flatMap { self.decrypt($0) }
                        let fingerprint = decoded.map { OTPSourceDiagnostics.fingerprint($0) } ?? "unavailable"
                        let payload = encoded.map { OTPSourceDiagnostics.payloadFingerprint($0) } ?? "unavailable"
                        let age = timestamp.map { String(now.timeIntervalSince($0)) } ?? "unavailable"
                        let date = timestamp.map { String($0.timeIntervalSince1970) } ?? "unavailable"
                        let reason = self.deliveryLedger.diagnosticReason(identity: identity, timestamp: timestamp, now: now)
                        let predatesStartup = timestamp.map { String($0 <= self.deliveryLedger.diagnosticStartupTime) } ?? "unavailable"
                        OTPSourceDiagnostics.record("stage=candidate cycle=\(cycle) source=firestore project=\(projectID) app=\(FirebaseManager.shared.app.name) document=\(document.reference.path) identity=\(identity) cache=\(snapshot?.metadata.isFromCache ?? false) pendingWrites=\(document.metadata.hasPendingWrites) sourceBundle=unavailable creationTime=unavailable modificationTime=unavailable timestampField=timestamp timestamp=\(date) ageSeconds=\(age) predatesStartup=\(predatesStartup) titleLength=unavailable bodyLength=unavailable extraction=none decryptedLength=\(decoded?.count ?? -1) otpMatchCount=\(decoded == nil ? -1 : (decoded!.range(of: #"^[0-9]{4,8}$"#, options: .regularExpression) == nil ? 0 : 1)) otpFingerprint=\(fingerprint) payloadFingerprint=\(payload) decision=\(reason)")
                    }
#endif
                    let candidates = documents.compactMap { document -> OTPDeliveryLedger.Candidate? in
                        guard let timestamp = document.data()["timestamp"] as? Timestamp else { return nil }
                        return .init(identity: OTPDeliveryLedger.identity(project: projectID,
                            pairing: pairingId, document: document.reference.path), timestamp: timestamp.dateValue())
                    }
                    guard let candidate = self.deliveryLedger.reserveNewest(candidates, now: Date()),
                       let document = documents.first(where: {
                           OTPDeliveryLedger.identity(project: projectID, pairing: pairingId,
                               document: $0.reference.path) == candidate.identity
                       }), let encryptedOTP = document.data()["encryptedOTP"] as? String,
                       let decryptedOTP = self.decrypt(encryptedOTP) else { return }
                    OTPSourceDiagnostics.record("stage=queued source=firestore identity=\(candidate.identity) otpFingerprint=\(OTPSourceDiagnostics.fingerprint(decryptedOTP))")
                    self.handleOTPDetected(otpCode: decryptedOTP, candidate: candidate, generation: generation)
                }
            }
    }


    // Purpose: Implements the handle otpdetected operation for this feature.
    // Parameters: otpCode.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    private func handleOTPDetected(otpCode: String, candidate: OTPDeliveryLedger.Candidate? = nil,
                                   generation: UUID? = nil) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let writeClipboard = {
                let pasteboard = NSPasteboard.general
                pasteboard.clearContents()
                pasteboard.setString(otpCode, forType: .string)
            }
            if let candidate {
                guard generation == self.listenerGeneration,
                      UserDefaults.standard.object(forKey: "syncOTPs") as? Bool ?? true,
                      self.deliveryLedger.complete(candidate, now: Date(), write: writeClipboard) else { return }
            } else {
                self.deliveryLedger.supersedeWithLocalDelivery(at: Date())
                writeClipboard()
            }

            self.lastOTPCode = otpCode
            OTPSourceDiagnostics.record("stage=clipboard-write source=\(candidate == nil ? "local-callback" : "firestore") identity=\(candidate?.identity ?? "unavailable") otpFingerprint=\(OTPSourceDiagnostics.fingerprint(otpCode))")
            self.lastOTPTime = Date()
            self.showOTPIndicator = true

            self.pingMenuBar(with: otpCode)
            NSSound(named: "Tink")?.play()

            DispatchQueue.main.asyncAfter(deadline: .now() + 5.0) { [weak self] in
                self?.showOTPIndicator = false
            }
        }
    }


    // Purpose: Implements the reshow last bubble operation for this feature.
    // Parameters: No parameters.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    func reshowLastBubble() {
        guard let otpCode = lastOTPCode, hasRecentOTP else { return }
        pingMenuBar(with: otpCode)
    }


    /// Called by CrossivaServer when an OTP arrives via the local TCP/BLE route instead of
    /// Firestore. Triggers the same bubble + sound + menu-bar animation as the Firestore path.
    func triggerBubble(otpCode: String) {
        OTPSourceDiagnostics.record("stage=candidate source=local-TCP-callback stableNotificationID=unavailable sourceBundle=unavailable creationTime=unavailable modificationTime=unavailable extraction=already-completed otpFingerprint=\(OTPSourceDiagnostics.fingerprint(otpCode))")
        handleOTPDetected(otpCode: otpCode)
    }


    // Purpose: Implements the ping menu bar operation for this feature.
    // Parameters: otpCode.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    private func pingMenuBar(with otpCode: String) {
        guard let appDelegate = self.delegate,
              let button = appDelegate.statusItem?.button else {
            return
        }

        button.contentTintColor = .systemGreen
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak button] in
            button?.contentTintColor = nil
        }

        if let existingWindow = currentBubbleWindow {
            existingWindow.contentView = nil
            existingWindow.close()
            currentBubbleWindow = nil
        }

        let bubbleWindow = OTPBubbleWindow(otpCode: otpCode, statusItemButton: button)
        self.currentBubbleWindow = bubbleWindow
        bubbleWindow.makeKeyAndOrderFront(nil)

        DispatchQueue.main.asyncAfter(deadline: .now() + 5.5) { [weak self] in
            if let window = self?.currentBubbleWindow {
                window.contentView = nil
                window.close()
            }
            self?.currentBubbleWindow = nil
        }

        animateMenuBarIcon(button: button)
    }


    // Purpose: Implements the animate menu bar icon operation for this feature.
    // Parameters: button.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    private func animateMenuBarIcon(button: NSStatusBarButton) {
        let animation = CAKeyframeAnimation(keyPath: "transform.scale")
        animation.values = [1.0, 1.2, 0.9, 1.1, 1.0]
        animation.keyTimes = [0, 0.2, 0.4, 0.6, 0.8]
        animation.duration = 0.5
        animation.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)

        button.layer?.add(animation, forKey: "bounce")

        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak button] in
            button?.layer?.removeAnimation(forKey: "bounce")
        }
    }


    // Purpose: Stops listening flow and performs cleanup.
    // Parameters: No parameters.
    // Returns: Void unless returned explicitly.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    func stopListening() {
        listenerGeneration = UUID()
        deliveryLedger.cancelPending()
        listener?.remove()
        listener = nil
    }


    // Purpose: Finalizes the instance before deallocation.
    // Parameters: No external parameters.
    // Returns: Void.
    // Notes: Release observers, timers, and retained resources here.
    deinit {
        stopListening()
    }


    // Purpose: Implements the decrypt operation for this feature.
    // Parameters: base64String.
    // Returns: String?.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    private func decrypt(_ base64String: String) -> String? {
        guard let data = Data(base64Encoded: base64String) else { return nil }

        do {
            guard let secretHex = sharedSecretHex else { return nil }
            let keyData = hexToData(hex: secretHex)
            let key = SymmetricKey(data: keyData)
            let sealedBox = try AES.GCM.SealedBox(combined: data)
            let decryptedData = try AES.GCM.open(sealedBox, using: key)
            return String(data: decryptedData, encoding: .utf8)
        } catch {
            return nil
        }
    }


    // Purpose: Implements the hex to data operation for this feature.
    // Parameters: hex.
    // Returns: Data.
    // Notes: Keep logic cohesive and avoid hidden side effects outside this scope.
    private func hexToData(hex: String) -> Data {
        var data = Data()
        var temp = ""
        for char in hex {
            temp.append(char)
            if temp.count == 2 {
                if let byte = UInt8(temp, radix: 16) {
                    data.append(byte)
                }
                temp = ""
            }
        }
        return data
    }
}
