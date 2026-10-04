# OTP receive diagnosis

**Superseded source conclusion:** See `OTP_SOURCE_DIAGNOSIS.md`. Read-only physical inspection proved the two repeated values are Google Messages sender titles prepended to extraction content. They are uploaded as new documents, so receive-side deduplication did not solve the source defect. The receive-side work below remains history; this pass fixes Android notification content selection.

The physical report confirms Android's clipboard contains the correct OTP. No live OTP contents were collected.

| Stage | Ordinary text | SMS/email OTP |
|---|---|---|
| Source | Clipboard text | SMS body / email notification extras |
| Extraction | None | First validated numeric match; split digits may be joined |
| Conversion | UTF-8 string | String; no integer conversion or digit replacement |
| Local send | Existing text transport | Same local text transport with extracted string |
| Additional payload | Ordinary clipboard payload | OTP_NOTIFICATION containing encryptedOTP |
| OTP serialization | N/A | Base64 AES-GCM combined bytes of the exact UTF-8 string |
| Mac decryption | Existing text receiver | CryptoKit AES.GCM.open then UTF-8 decoding |
| Clipboard delivery | Received text | Previously every recent notification in an unordered snapshot |

The Mac OTP snapshot handler previously iterated all notification documents younger than 30 seconds. Every decrypted value different from lastOTPCode queued a clipboard write. An older document later in that snapshot could overwrite a newer OTP; repeated snapshots could also replay old values. This replaces the clipboard value with another valid OTP rather than converting its digits. Future timestamps were previously accepted too.

The initial newest-timestamp fix was insufficient: its watermark was only in memory, document identity was discarded, and no consumed state was persisted. A physical retest reported continued historical replay. Two different Crossiva executables were subsequently found running simultaneously, each with independent in-memory state. This also means the prior physical behavior cannot be attributed to a single executable with certainty.

The revised fix uses the stable Firestore document path, scoped by project and pairing ID, encoded and SHA-256 hashed. It persists consumed identity hashes and a timestamp watermark in Application Support at `com.singheverything.crossiva/otp-delivery-ledger.json`. No OTP plaintext or OTP hash is stored. The directory uses mode 0700 and the ledger/lock files use mode 0600. Writes are atomic; failure/corruption disables cloud auto-delivery rather than forgetting consumed history.

Lifecycle: snapshot discovery -> read creation `timestamp` and stable document identity -> reject missing/future/pre-start/30-second-old timestamps and consumed identities -> select newest remaining candidate -> atomically reserve its identity and advance the watermark -> queue decryption/delivery -> recheck pending reservation, current listener generation and persisted watermark -> synchronous clipboard write under the shared file lock. Marking consumed occurs BEFORE queuing/writing, so a crash can drop an OTP but cannot repeat it. The next scan reloads the ledger and rejects it. Updating a consumed document's timestamp cannot make it eligible again.

The startup cutoff rejects all pre-launch notifications, even without a preexisting ledger. Equal timestamps choose one deterministically and suppress alternatives. Newer queued notifications supersede older ones; stopping/replacing the listener invalidates queued work. Newer local OTP delivery also invalidates queued cloud delivery. File locking and reloading protect against two updated app instances reserving the same notification. An older executable does not participate in this lock and must be quit before retesting.

No query, rules, FCM, transport or encryption implementation changed. There is no Notification Center database scanning implementation in this repository; this manager uses Firestore's `timestamp` field, not a notification modification date.

Synthetic tests cover T1=75471, T2=242226, T3=34566 (only T3 selected), identical scans (none), T4=454545 (only T4), restart (none), and T5=012345 (once). They also cover close arrivals, queued completion races, cross-instance reservations, timestamp updates on consumed documents, future/expired timestamps, corruption and restart after reservation before completion. All seven required strings pass clipboard callback checks, and the existing Android tests verify detector/encrypted-payload preservation. No live document contents were inspected.

The separate Test OTP Detection action generates a random number, but the user confirmed the reproduction uses actual SMS/email, so that action was left unchanged.

Retest with synthetic SMS/email only: send `Your OTP is 34566.` followed by `Your OTP is 454545.` within 30 seconds, then repeat with the remaining regression values. Android and Mac should agree, and notification refresh/reconnection must not restore older values. Do not collect or log real OTPs, keys, clipboard contents or auth material.
