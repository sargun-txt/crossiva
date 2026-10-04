# OTP History classification

The physical report establishes arrival of the complete synthetic message `Your verification code is 314159`. It does not by itself establish that the digits alone were automatically copied.

Android's local OTP and ordinary text paths use `LocalSyncManager.onClipboardContent`, whose contentType defaults to `text`. The local text frame is 0x01; there is no separate OTP wire flag to lose. The separate cloud OTP-notification payload is labelled OTP_NOTIFICATION. Notification extraction, transport serialization and those payloads were not changed.

The Mac receiver's existing OTP-bubble detector accepts only standalone 4–8 digit text. It therefore does not treat the complete phrase as a bare OTP for that auto-copy/bubble path. This path was left unchanged as requested.

The independent History classifier in history.swift similarly accepted only an all-numeric string of at most eight characters. It classified the phrase as Text. ClipboardItem previously stored content, time, direction and image/file flags, without an OTP category. History is currently an in-memory array, not a persisted history database; no persisted category field exists to repair. The OTP tab correctly filters its enum `.otp`, but the old mapping never assigned that value to formatted OTP messages.

Minimal fix: ClipboardItem now assigns semantic `historyType` metadata through ClipboardHistoryClassification at creation, and exposes the extracted code as `extractedOTP`. The view uses that metadata instead of its duplicate inline classifier. The HistoryFilter enum and icons are unchanged, moved to the Foundation-only classification file for model/test access. OTP messages with one unambiguous 4–8 digit token and OTP/code/sign-in context are categorized as OTP, with leading zeroes retained. Images, files and URLs retain their categories; ambiguous multi-number messages stay Text. Original content and clipboard writes are unchanged.

Regression tests validate the four requested phrases against extracted code, category, unchanged original content, OTP-tab inclusion and Text-tab exclusion. Additional checks cover standalone codes, negative/ambiguous text, file/image precedence and URLs. The received semantic History category is OTP while the existing transport carrier remains text; no new protocol type was introduced.

No notification source mapping, TCP/BLE, crypto, pairing, Firestore rules or durable OTP-ledger behavior changed in this pass. A physical retest of the History fix is still required.
