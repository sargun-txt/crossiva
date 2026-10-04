import Foundation

func runClipboardHistoryClassificationTests() {
    let cases = [("Your verification code is 314159", "314159"), ("Code: 012345", "012345"),
                 ("OTP is 111111", "111111"), ("Use 222222 to sign in", "222222")]
    for (body, code) in cases {
        let item = ClipboardItem(content: body, timestamp: Date(), deviceName: "Synthetic Phone", direction: .received)
        check(item.extractedOTP == code, "synthetic history OTP extracted exactly including leading zero")
        check(item.historyType == .otp, "formatted OTP history metadata is OTP")
        check(item.content == body, "history classification preserves transported text")
        check([item].filter { $0.historyType == .otp }.count == 1, "OTP tab predicate includes formatted OTP")
        check([item].filter { $0.historyType == .text }.isEmpty, "formatted OTP excluded from Text tab")
    }
    for code in ["34566", "454545", "012345", "111111", "999999", "1234", "12345678"] {
        check(ClipboardHistoryClassification.extractedOTP(from: code) == code, "standalone synthetic OTP retained")
    }
    for text in ["Invoice number 314159", "hello", "", "123", "123456789", "OTP is 111111 or 222222"] {
        check(ClipboardHistoryClassification.category(content: text, isImage: false, isFile: false) == .text,
              "non-OTP or ambiguous history remains Text")
    }
    check(ClipboardHistoryClassification.category(content: "OTP is 111111", isImage: true, isFile: false) == .screenshots,
          "image metadata takes precedence over text classification")
    check(ClipboardHistoryClassification.category(content: "314159", isImage: false, isFile: true) == .files,
          "numeric filename remains a file")
    check(ClipboardHistoryClassification.category(content: "https://example.test/code/314159", isImage: false, isFile: false) == .links,
          "URL remains a link")
}
