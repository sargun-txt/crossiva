# Confirmed OTP source defect

Read-only physical-device notification inspection identified both reported values in Google Messages `android.title`, the sender/contact field, not Crossiva's own notification or bubble. No live notification body, key or OTP plaintext was printed. Comparisons used labels and fingerprints.

| Reported case | Android source | Field | Stable record fingerprint |
|---|---|---|---|
| history A (user-reported five-digit value) | com.google.android.apps.messaging | android.title | 583ab8547dda3fe8b11730eef1270640c0104972336bfd1b641fcdf314d04e5e |
| history B (user-reported six-digit value) | com.google.android.apps.messaging | android.title | f4670008dbe88b0efec8400b72101be78de6ce9520b6c4f8771d7589c52364d8 |

Android notification records had old creation timestamps but newer modification timestamps: A creation 1790842212797 / update 1791099319185 milliseconds; B creation 1790842212816 / update 1791099319195 milliseconds. Those are notification/conversation lifecycle dates, not OTP creation dates. New messages refresh the same sender conversation notification.

The first divergence was `EmailOTPListenerService` assembling `title + text + bigText + subText` before calling its first-numeric-match extractor. Numeric SMS sender titles therefore won before the new message's body. The actual SMS BroadcastReceiver reads the message body and does not prepend a sender title; the notification listener is an independent path which also watches SMS apps.

A read-only server query of the current pairing in crossiva-dev-ca returned 11 OTP_NOTIFICATION documents. In-memory authenticated decryption and label-only comparison established that every document held one of the two reported sender values. Creation and modification dates were equal; the explicit timestamp field closely matched creation. No incorrectly parsed or refreshed backend timestamps were found. This was new publication of wrong source content, not the same Firestore document becoming new again. Latest matching records:

- A: notifications/XzysqpIdI1twMmJnYwlt, created 2026-10-04T07:35:19.780915Z.
- B: notifications/n09LQ3F75ld10gkrYt2W, created 2026-10-04T07:34:36.772439Z.

The Mac snapshot deliberately returns historical documents, but those read during inspection were all older than the freshness window. It has no Notification Center scanning/database path. Firestore records do not contain the original notification bundle, title/body or original creation/modification dates; these cannot be reconstructed from its timestamp alone.

No self-notification feedback loop was established: the identified sources are Google Messages, and Android's existing source allow-list rejects Crossiva and legacy Crossiva app identifiers before production OTP extraction. No production hardcoded occurrences of either reported value were found. The manual Test OTP Detection action generates a random synthetic value and was not involved in the reported actual-SMS reproduction.

Minimal fix: messaging notifications provide only their message body to the unchanged extractor. Expanded bigText supersedes compact text; sender title and account subText are excluded. Email sources retain subject support after body content. Dedupe/reservation logic was not changed in this pass; only read-only diagnostic accessors were added to the ledger.

Regression tests cover both reported numeric sender titles against all seven requested codes plus the latest two synthetic inputs; empty bodies cannot fall back to sender numbers; expanded bodies take precedence; email bodies precede numeric subjects. Self-source tests cover com.singheverything.crossiva, com.bunty.clipsync and com.OP.ClipSync.

Debug metadata logs:

```sh
log stream --style compact --level info --predicate 'subsystem == "com.singheverything.crossiva" AND category == "OTPSource"'
adb -s R5GL123RZXX shell setprop log.tag.CrossivaOTP DEBUG
adb -s R5GL123RZXX logcat -s CrossivaOTP:D '*:S'
```

OTP fingerprints use a random per-launch HMAC key which is never logged, preventing brute-force reversal of short numeric codes. Ciphertext SHA-256 fingerprints correlate Android uploads with Mac Firestore documents across clients. Mac diagnostics report unknown original-source fields as unavailable, identify server/cache snapshots and log local callbacks separately. No protocol, crypto, Firestore rules, pairing, FCM routing or normal clipboard path changed.

Physical retest must update Android: the production correction is in Android notification content selection. The new Mac build adds source diagnostics, not another speculative receive/dedupe fix. No physical post-fix transfer has yet been claimed.
