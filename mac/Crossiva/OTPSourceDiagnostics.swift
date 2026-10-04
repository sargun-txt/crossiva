import Foundation
import CryptoKit
import OSLog

/// DEBUG diagnostics only. A per-launch HMAC prevents brute-forcing logged short OTPs.
enum OTPSourceDiagnostics {
    private static let key = SymmetricKey(size: .bits256)
    private static let logger = Logger(subsystem: "com.singheverything.crossiva", category: "OTPSource")
    static func fingerprint(_ text: String) -> String {
        HMAC<SHA256>.authenticationCode(for: Data(text.utf8), using: key)
            .map { String(format: "%02x", $0) }.joined()
    }
    static func payloadFingerprint(_ encoded: String) -> String {
        SHA256.hash(data: Data(encoded.utf8)).map { String(format: "%02x", $0) }.joined()
    }
    static func record(_ metadata: String) {
#if DEBUG
        logger.info("\(metadata, privacy: .public)")
#endif
    }
}
