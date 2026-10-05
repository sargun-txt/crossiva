# Crossiva observability

Crossiva emits structured, metadata-only events. A line has the form `EVENT key=value key=value …`.

**Implementations:**

| Platform | API | File | Default sink |
|---|---|---|---|
| Android | `CrossivaLog.emit` | `domain/CrossivaLog.kt` | logcat tag `CrossivaEvent`, INFO |
| macOS | `CrossivaLog.emit` | `CrossivaLog.swift` | `NSLog` |
| Functions | — | — | only `CLOUD_ERROR op=fcm_send code=<domain code>` |

The transfer journal and coordinator build their lines with the same formatter, so every transfer event uses one structure.

## 1. Safe by construction

Values can only be attached as `SafeValue`. The accepted kinds are:

| Accepted value | Rendered as |
|---|---|
| enum constant | its stable wire name (Kotlin `LogToken`, Swift `String` raw value) |
| integer, boolean | itself |
| transfer ID | first 8 characters, only if the input is hex/UUID-shaped; otherwise `invalid` |
| reason token | `[A-Za-z][A-Za-z0-9_]{0,47}`; anything else becomes `redacted` |

**Further safeguards:**
- There is no `SafeValue` constructor for arbitrary strings. Clipboard text, OTP values, file names and paths, keys, HMACs, frames, FCM tokens, UIDs and pairing or peer identifiers therefore cannot reach an event line.
- Keys must match `[a-z][a-zA-Z0-9]{0,23}`; anything else is dropped.
- A reason token is code-defined (for example `setup_timeout`). An OTP fails the pattern because it starts with a digit; free text with spaces or punctuation is redacted.
- Transfer IDs are random UUIDs and carry no secret. They are the only correlation ID.
- The peer appears only in the journal, as an 8-byte SHA-256 digest prefix. It never appears in events.

## 2. Events

| Event | Fields | Emitted by |
|---|---|---|
| `TRUST_STATE` | old, new, reason | Android `DeviceManager.transitionTrust`; Mac `PairingManager.transition` |
| `CAPABILITY_NEGOTIATED` | tcpV2, otp, largeFile, cloudWake (flags), maxChunk, maxFile | `PeerCapabilityStore.acceptAuthenticated` (both); never the peer ID or app version |
| `TRANSPORT_SELECTED` | id, data=`tcpV2`, chunk, woke, kind | coordinator, immediately before `sending` |
| `TCP_AUTH_OK` | role (`receiver`, `setup_initiator`, `setup_responder`), kind | header MAC, timestamp, direction and replay passed (Android `AndroidTcpReceiver`, Android setup initiator, Mac `CrossivaServer`) |
| `TCP_AUTH_REJECTED` | role, code (+ `frame` reason on Android) | header or setup verification failed |
| `TRANSFER_STATE` | id, old, new, reason (+ direction, kind on create) | journal, on every accepted transition |
| `TRANSFER_STATE_REJECTED` | id, old, new, reason | journal, on an illegal transition |
| `TRANSFER_RETRY` | id, attempt, code | coordinator |
| `TRANSFER_COMPLETED` | id, direction, kind, bytes, verified, retries | journal |
| `TRANSFER_FAILED` | id, code, retryable, severity, direction, kind | journal (including restart reconciliation) |
| `TRANSFER_DUPLICATE_SUPPRESSED` | id, code=`duplicate_suppressed`, kind | coordinator |
| `WAKE_REQUESTED` | id, reason, accepted | coordinator, after the payload-free wake request |
| `WAKE_RECEIVED` | type=`peer_wake`, trusted | Android `MyFirebaseMessagingService`; Mac `didReceiveRemoteNotification` |
| `CLOUD_ERROR` | op, code, type (exception class name) | wake writer, sign-in, FCM token register/write/cleanup, Firestore listeners, OTP relay; Functions FCM send |
| `CLIENT_ACTIVE` (Mac only) | active, count | `CrossivaServer` when `hasActiveClient` changes |
| `CRASH_REPORTED` | component, code, type | `CrashReports.record` (both), whenever a sanitized non-fatal is sent to Crashlytics |
| `WAKE_DELIVERY` (Functions) | id (first 8 chars of the request nonce), outcome, code | `notifyPeerWake` |
| `CLEANUP` (Functions) | job, deleted, pages, complete, failed | every scheduled cleanup |

**Example lines:**

```
TRANSFER_STATE id=3f9a1c2e old=connecting new=negotiating reason=capability_gate
TRANSFER_FAILED id=3f9a1c2e code=connection_closed retryable=true severity=warning direction=outbound kind=file
CLOUD_ERROR op=fcm_token_write code=cloud_permission_denied type=FirebaseFirestoreException
CAPABILITY_NEGOTIATED tcpV2=true otp=true largeFile=true cloudWake=true maxChunk=4194304 maxFile=68719476736
```

## 3. What is never logged

These never appear in an event line or in the persisted journal:
- clipboard text, OTP values and file contents;
- filenames and file paths;
- pairing secrets, keys, HMACs and raw authenticated frames;
- FCM tokens, Firebase UIDs, pairing and peer identifiers, document paths and project IDs;
- exception messages, which can embed paths, tokens or text. Only the exception class name is logged.

**Legacy debug-only diagnostics** remain:
- `CrossivaTCP` and `CrossivaOTP` on Android, gated by `Log.isLoggable(DEBUG)`;
- `OTPSourceDiagnostics` on macOS, `#if DEBUG`.

They log only lengths, flags, session fingerprints (SHA-256 prefixes), and OTP fingerprints made with an HMAC under a per-process random key. This pass removed:
- uid, pairing ID, project and document path from Firestore failure logs on both platforms;
- the `content://` URI and staged path from the Android share and clipboard logs;
- IP and port from the Android probe and BLE logs;
- the document path from the Mac OTP diagnostics.

## 4. Enforcement (tests)

| Test | Android | macOS |
|---|---|---|
| Secret-feed runs: a clipboard string, OTP, file name, peer ID, 32-byte hex key, HMAC, FCM token and UID go through full coordinator lifecycles (success, duplicate, mapped raw errors carrying secrets in their messages, unknown error, revocation, restart), inbound journal, wake, cloud errors, capability negotiation. Every captured line is scanned for each secret and fragment, and must match the structured grammar. The persisted journal is scanned too. | `SafeLoggingTest` | `runSafeLoggingTests` |
| Source scan: every `Log.*` / `print` / `NSLog` / diagnostics call is checked for interpolated sensitive identifiers, unless wrapped in a fingerprint or reduced to a length, count or flag | `DataPlaneInvariantTest.logCallsNeverInterpolateSensitiveValues` | `runDataPlaneInvariantChecks` |
| Transfer and cloud code log only through `CrossivaLog` | `transferAndCloudCodeLogsOnlyThroughStructuredEvents` | — |

## 5. Crashlytics

Crossiva reports to Crashlytics only through `CrashReports`:
- Android: `domain/CrashReports.kt`
- macOS: `CrossivaLog.swift`

**What a report contains:**
- **Android:** a `SanitizedCrashReport("component=<token> code=<domain code> type=<class>")` carrying the original stack frames. Frames are code locations only. The message and cause chain are dropped.
- **macOS:** an `NSError` in domain `com.singheverything.crossiva.report` whose userInfo holds exactly `component`, `code` and `type`. There is no localized description, underlying error or path.

**Fatal crashes:**
- **Android:** sanitized too. `CrashReports.installFatalSanitizer()` wraps Crashlytics' uncaught-exception handler.
- **macOS:** signal and NSException crash reports are produced by the Crashlytics SDK itself and cannot be rewritten (see §6).

**Never set:** custom keys, user IDs and breadcrumb logs.

**Local logs:** `Log.*` calls carry only an exception's class name (`CrossivaErrors.detail`), never the throwable.

**Tests:**

| Check | Android | macOS |
|---|---|---|
| Secret-feed sanitization (clipboard text, OTP, file name, path, `content://` URI, IP, pairing ID, UID, document path, FCM token, key, BLE address, device name) | `DiagnosticsPrivacyTest` | `runCrashPrivacyTests` |
| Source guards: Crashlytics only via the sanitizer, no raw throwables in logs | `DiagnosticsPrivacyTest` | `runCrashPrivacyTests` |
| No advertised names, device names, BLE addresses or IPs in BLE/endpoint logs | `DiagnosticsPrivacyTest.bleAndEndpointLogsNeverPrintNamesAddressesOrIps` | `runBleLogPrivacyTests` |

## 6. Not covered

- **Mac fatal crashes.** On the Mac, fatal signal and NSException reports are generated by the Crashlytics SDK and include its standard crash context. They are not rewritten.
- **Platform and SDK logs.** Logs written by Android, macOS and the Firebase SDKs themselves are outside Crossiva's control.
