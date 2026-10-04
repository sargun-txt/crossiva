import Foundation

enum HistoryFilter: String, CaseIterable {
    case all = "All", text = "Text", otp = "OTP", links = "Links", screenshots = "Screenshots", files = "Files"

    var systemIcon: String {
        switch self {
        case .all: return "square.grid.2x2"
        case .text: return "text.alignleft"
        case .otp: return "key.horizontal"
        case .links: return "link"
        case .screenshots: return "camera.viewfinder"
        case .files: return "doc.fill"
        }
    }
}

/// Semantic history metadata only; never changes clipboard content or transport bytes.
enum ClipboardHistoryClassification {
    static func extractedOTP(from content: String) -> String? {
        let text = content.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.range(of: #"^[0-9]{4,8}$"#, options: .regularExpression) != nil { return text }
        let context = #"(?i)\b(?:otp|code|verification|one[ -]time password|sign[ -]in)\b"#
        guard text.range(of: context, options: .regularExpression) != nil else { return nil }
        let expression = try! NSRegularExpression(pattern: #"(?<![A-Za-z0-9])[0-9]{4,8}(?![A-Za-z0-9])"#)
        let matches = expression.matches(in: text, range: NSRange(text.startIndex..., in: text))
        // Ambiguous messages remain text; do not guess between multiple numeric tokens.
        guard matches.count == 1, let range = Range(matches[0].range, in: text) else { return nil }
        return String(text[range])
    }

    static func category(content: String, isImage: Bool, isFile: Bool) -> HistoryFilter {
        if isImage { return .screenshots }
        if isFile { return .files }
        if content.hasPrefix("http") || content.hasPrefix("www") { return .links }
        return extractedOTP(from: content) == nil ? .text : .otp
    }
}
