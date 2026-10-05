# Crossiva error model

**Single source of truth:** the shared fixture `protocol/crossiva-errors-v1.json`. It defines every code, each code's attributes, and every low-level → domain mapping.

**Implementations:**

| Platform | Model | Mapper | User-facing text |
|---|---|---|---|
| Android | `domain/CrossivaError.kt` | `domain/CrossivaErrors.kt` | `domain/CrossivaErrorCopy.kt` |
| macOS | `CrossivaError.swift` (`CrossivaError`) | `CrossivaError.swift` (`CrossivaErrors`) | `CrossivaError.swift` (`CrossivaErrorCopy`) |
| Functions | — | `routing.js` `classifyMessagingError` (FCM send errors only) | — |

**Tests that check each implementation against the fixture:**
- Android: `CrossivaErrorModelTest`
- Mac: `runErrorModelTests`
- Functions: `routing.test.js`

UI and business logic consume `CrossivaError` values, never raw exceptions. Codes are stable machine identifiers that the transfer journal persists. A code is never renamed or reused. A retired code decodes to its successor and is never written again.

| Retired code | Successor |
|---|---|
| `transient_disconnect` | `connection_closed` |

## 1. Codes

Each code defines:
- **Retryable:** whether the coordinator may retry it automatically, and then only before the first payload byte.
- **Severity:** `info`, `warning`, `error` or `critical`.
- **Category:** the safe user-facing category.
- **Recovery:** the safe next action for the user.

| Domain | Code | Retryable | Severity | Category | Recovery |
|---|---|---|---|---|---|
| trust | `peer_untrusted` | no | error | pairing | pair_again |
| trust | `peer_revoked` | no | error | pairing | pair_again |
| trust | `key_unavailable` | no | error | pairing | pair_again |
| policy | `policy_blocked` | no | info | settings | change_settings |
| capability | `not_negotiated` | **yes** | warning | connection | retry |
| capability | `capability_unsupported` | no | warning | compatibility | update_apps |
| capability | `payload_too_large` | no | warning | compatibility | send_smaller |
| capability | `protocol_incompatible` | no | error | compatibility | update_apps |
| transport | `peer_unreachable` | **yes** | warning | connection | check_connection |
| transport | `wake_failed` | **yes** | warning | connection | check_connection |
| transport | `connection_timeout` | **yes** | warning | connection | retry |
| transport | `connection_closed` | **yes** | warning | connection | retry |
| transport | `authentication_failed` | no | critical | security | pair_again |
| transport | `replay_rejected` | no | critical | security | retry |
| transport | `session_mismatch` | no | critical | security | retry |
| transfer | `integrity_failed` | no | critical | security | retry |
| transfer | `io_failed` | no | error | storage | check_storage |
| transfer | `interrupted` | no | warning | transfer | retry |
| transfer | `cancelled` | no | info | cancelled | none |
| transfer | `duplicate_suppressed` | no | info | transfer | none |
| cloud | `cloud_unavailable` | **yes** | warning | cloud | check_connection |
| cloud | `cloud_permission_denied` | no | error | cloud | pair_again |
| cloud | `cloud_rejected` | no | error | cloud | update_apps |
| cloud | `token_invalid` | no | error | cloud | sign_in |
| cloud | `region_mismatch` | no | error | cloud | pair_again |
| internal | `unknown` | no | error | transfer | retry |

**Codes added beyond the requested taxonomy:**
- `policy_blocked`: the local sync toggle is off.
- `not_negotiated`: renegotiation is still possible.
- `cloud_rejected`: Firestore refused a malformed or unsupported request.
- `unknown`: the containment bucket for anything unmapped.

**Codes that never appear in the journal:**
- `duplicate_suppressed` is an outcome of `send()` (the ticket's `duplicate = true` plus an event). It is never a journal failure.
- Every other code can appear as a journal `failureCode`; the fixture's `journalFailureCodes` lists them.

**Retry and security rules:**
- No `security`-category or `critical` error is ever retryable.
- Once the first payload byte has been written, a retryable fault becomes `interrupted` and is never re-sent automatically.

## 2. Mappings

Each fixture section is a table from a low-level condition to a domain code. Both platforms test every row.

| Fixture section | Source | Android | macOS |
|---|---|---|---|
| `frame` | TCP v2 codec reasons | `TcpFrameProtocol.Reason` (all 22) | `TcpFrameError` (the 18 that exist in Swift) |
| `frameSenderOverrides` | a source shorter or longer than declared, on the sender | `source_size_mismatch` → `io_failed` | `StreamError.sourceSizeMismatch` → `io_failed` |
| `ble`, `bleMacOnly` | BLE v2 (CLB2) envelope rejections | `BleControlProtocol.Reason` | `BleControlError` (adds `uncorrelatedResponse` → `session_mismatch`) |
| `setupOutcome` | authenticated setup result | `TcpSetupVerification.Result` | coordinator `AuthOutcome` |
| `posix` | errno names | errno names parsed from libcore socket messages | `POSIXErrorCode`, `NWError.posix`, `POSIXError`, `NSPOSIXErrorDomain` |
| `socket` | refused, no route, unknown host, timeout, reset, end of stream, closed, cancelled | `java.net.*`, `EOFException`, `CancellationException` | `NWError` (`.posix`, `.dns`, `.tls` → `authentication_failed`), `CancellationError` |
| `file` | not found, permission, no space, read-only, exists, security denied | `java.io`/`java.nio.file` exceptions, `SecurityException` | `CocoaError` file codes |
| `crypto` | bad GCM tag, invalid key, malformed key | `AEADBadTagException`, `InvalidKeyException`, malformed hex | `CryptoKitError` |
| `firestore` (+ `firestoreGrpcNumbers`) | Firestore status | `FirebaseFirestoreException.code.name` | `FIRFirestoreErrorDomain` gRPC number |
| `firebaseAuth` (+ `firebaseAuthMacCodes`) | Firebase Auth | `FirebaseAuthException.errorCode`, `FirebaseNetworkException`, `FirebaseTooManyRequestsException` | `FIRAuthErrorDomain` codes |
| `fcmClient` | FCM token APIs | `IOException("SERVICE_NOT_AVAILABLE")` and similar | — |
| `fcmServer` | Admin SDK `messaging/*` send errors | — | — (Functions `classifyMessagingError`) |
| `region` | Firebase project/region checks: project mismatch, unknown region, region changed, wrong app, issuer mismatch, missing config, client mismatch | `CloudRegionException` (thrown by `CloudAuth`/`FirestoreManager` via `CrossivaRegions`) | `CloudRegionError` (via `FirebaseRegion`) |

**Coordinator-originated codes:**

| Condition | Code |
|---|---|
| step timeout | `connection_timeout` |
| no endpoint | `peer_unreachable` |
| wake not accepted | `wake_failed` |
| wake wait expired | `peer_unreachable` |
| illegal transition | `unknown` |
| trust lost mid-transfer | `peer_revoked` or `peer_untrusted` |
| duplicate inside the window | `duplicate_suppressed` |

**Containment:**
- Ports should throw domain errors.
- When a port throws a raw platform error, the coordinator maps it inside the retry loop, so retry policy still applies. For example, a raw `ECONNREFUSED` is retried as `peer_unreachable`.
- Anything unrecognised becomes `unknown` and is never retried.
- A mapper reads exception messages only to find platform error names (errno names, FCM codes). It never logs, stores or displays them.

## 3. Consumption rules

- **UI text:** UI shows `CrossivaErrorCopy.message(code)`, chosen by category and recovery action. Exception text and machine codes never reach the user.
  - Android: `LocalSyncManager.userMessage` delegates to it.
  - macOS: `CrossivaTransfers.userMessage(for:)` delegates to it, and `CrossivaServer.lastError` is a `CrossivaError`.
- **Cloud permission handling:** this keys on the mapped domain code.
  - Android: `FirestoreManager.handleListenError`.
  - macOS: `PairingManager.handleCloudPermissionError`.
  - On macOS this fixed a latent bug: the handler compared only the error code (`7`), so any other domain's code 7 could have triggered an unpair.
- **Persistence:** the journal persists only the code string.

## 4. Adding a code

1. Add it to `crossiva-errors-v1.json`, with every attribute plus any mapping rows.
2. Add it to both enums and to the copy helpers.
3. Run the Android, Mac and Functions suites. Each fails until its implementation matches the fixture.

Never repurpose an existing code.
