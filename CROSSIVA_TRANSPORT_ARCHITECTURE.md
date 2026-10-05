# Crossiva transport architecture

Application and UI code no longer orchestrates BLE, TCP sockets, cloud wake, retries or
transfer state. It calls one operation and observes the journal:

| Platform | Send | Observe |
|---|---|---|
| Android | `CrossivaTransfers.send(context, OutgoingItem)` (via `LocalSyncManager` facades) | `coordinator.journal.snapshot` (`StateFlow`) |
| macOS | `CrossivaTransfers.shared.send(OutgoingItem)` / `sendFiles(_:)` | `CrossivaTransfers.shared.records` (`@Published`) |

`PeerTransportCoordinator` (Kotlin `transfer/PeerTransportCoordinator.kt`, Swift
`PeerTransportCoordinator.swift`) decides how to establish and execute each secure transfer.
The lifecycle it drives is specified in `CROSSIVA_TRANSFER_LIFECYCLE.md` and the shared fixture
`protocol/transfer-lifecycle-v1.json`.

## 1. Control plane vs data plane

| Plane | Transport | May carry | Never carries |
|---|---|---|---|
| Control | BLE v2 (CLB2, authenticated + replay-checked) | endpoint resolution (`ping` → `ping_ack` with IP), transfer intent (`text_incoming`/`file_incoming` → `tcp_ready`), wakeup hint | clipboard, OTP, image or file payloads (outbound) |
| Control | Firestore `wakeRequests` → FCM `peer_wake` | `pairingId`, author UID, `reason: "transfer"`, server timestamp | any content, sizes, names, IDs in the push |
| Data | TCP v2 (CLS2): HMAC-authenticated header, AES-256-GCM chunks bound to session/type/size/index, replay cache | every clipboard, text, image and file payload | — |
| Exception (§1.1) | Firestore `notifications` (encrypted OTP relay) | one end-to-end-encrypted OTP code | anything that is not an OTP-shaped code |

**The data-plane rule:**
- Clipboard, text, image and file payloads travel peer-to-peer over authenticated TCP v2 only.
- BLE and `wakeRequests` are control plane only.
- The single, temporary exception is the encrypted OTP relay in §1.1.

**Removed in 9eb4fa6:**

- Android small-payload sends inside the BLE wakeup ping (`directPayload`).
- Mac small-text sends inside the BLE `pushText` envelope.
- Android `PendingCloudApproval` → `approveCloudTransfer` → `FirestoreManager.sendClipboard`.
- Android hybrid-mode clipboard copies sent only to Firestore (`ClipboardAccessibilityService`).
- Mac `uploadClipboard` fallback to Firestore when the local send failed.

**Removed in the hardening pass:**
- **Android `CrossivaSender` legacy helpers** (`sendText`, `sendImage`, `sendFile`, `sendImageFile`, `sendFileStream`, `TransferProfile`). Only `sendAuthenticated`, called by `AndroidTransferWire`, and the no-data `probeTcp` remain.
- **Unused gates in `PeerCapabilityStore`** (`require`, `requireTransfer`). They duplicated the coordinator's capability logic; `TransferGates` is the only transfer gate.
- **The `directPayload` slot on Android's outbound `WakeupPing`.** Outbound BLE now has no field that can hold content.
- **Client uploads to `clipboardItems`.** Firestore rules now deny them (`allow create: if false`). Members can still read and delete documents written by older app versions.

### 1.1 Temporary architectural exception: encrypted OTP relay

The Android `OTPNotificationService` writes detected OTP codes to the Firestore `notifications` collection, and `OTPNotificationManager` on the Mac reads them. This lets OTPs reach the Mac while the devices are apart. The relay is kept pending a final product decision. It is an exception, not a data plane.

**How it is bounded:**
- **End-to-end encrypted.** The code is AES-256-GCM encrypted with the pairing key before upload (`[IV 12][ciphertext][tag 16]`, base64). Firebase only ever sees ciphertext. Encryption failure means nothing is uploaded; there is no plaintext fallback.
- **OTP-only on the client.**
  - `publishEncryptedOTP` refuses anything that is not OTP-shaped (`isRelayableOtp`: 4–16 characters of `[A-Za-z0-9 -]`, at least 3 digits) with `NOT_AN_OTP`.
  - Only the OTP detectors (`OTPListeningService`, `EmailOTPListenerService`) and the legacy debug button that sends a fixed test OTP call it.
  - Clipboard, share and coordinator code never reference it. `DataPlaneInvariantTest` enforces the caller set.
- **OTP-only in the rules.**
  - The document must have `type == 'OTP_NOTIFICATION'` and exactly the OTP fields.
  - `encryptedOTP` must be 44–60 characters, which is base64 of at most a 16-byte code. Anything larger (clipboard text, images, files) is refused.
  - Emulator tests cover the bound, oversize ciphertext, extra fields and wrong types.
- **Short-lived.** A scheduled Function deletes notifications older than 30 minutes.
- **Never written by the Mac.** `runDataPlaneInvariantChecks` enforces that the Mac never writes `notifications`.

**No new feature may use this exception without an explicit architecture decision.** The Android and Mac Firestore write-target tests fail if any new payload-bearing collection or writer appears.

**Kept for backward compatibility (receive-only):**
- Inbound BLE `pushText` from older Macs.
- Inbound BLE `directPayload` from older phones (Mac `handleDirectBLEPayload`).
- Inbound `clipboardItems` listeners and the legacy `wake_up` fetch. After the rules change, no new documents can be created, so these only drain existing ones.

Source-scan tests fail the build if any of these appear:
- a Firestore write outside the allowlist (Android: `pairings`, `wakeRequests`, `notifications` from the OTP relay only, and `fcmTokens` from `FCMTokenManager` only; Mac: `pairings`, `wakeRequests`);
- an outbound BLE content field;
- a client socket outside the sender, setup or diagnostics code;
- a payload stream outside the coordinator's wire layer;
- a legacy send helper;
- a log call interpolating sensitive values.

The tests are Android `DataPlaneInvariantTest` and Mac `runDataPlaneInvariantChecks`.

## 2. Transport selection

```
send(item, peer)
  ├─ validating:     trust phase, key material, local policy           (no I/O)
  │                  known capabilities: content + size gate          (no I/O)
  ├─ connecting:     resolve authenticated-local endpoint
  │     Android → Mac: Wi-Fi up → BLE IP resolution (or cached) → TCP reachability probe
  │                    → BLE wakeup hint (control)
  │     Mac → Android: BLE ping → ping_ack(IP) → text_incoming/file_incoming → tcp_ready
  ├─ wakingPeer:     only if no endpoint AND wake permitted (below); one payload-free wake,
  │                  then poll for a local endpoint for ≤ wakeWaitMs
  ├─ authenticating: only if no negotiated capabilities for this peer (e.g. after restart)
  │     Android: runs TcpSetupVerification (setup_probe/setup_ack, manifest exchange)
  │     Mac:     waits for the phone's authenticated renegotiation (prompted by the BLE ping)
  ├─ negotiating:    capability + limit gate against the authenticated negotiation result
  ├─ sending:        authenticated TCP v2, chunk size chosen automatically
  └─ verifying → completed
```

**Wake is permitted only if all of these hold:**
- trust phase is `backgroundReady`;
- hybrid mode;
- negotiated capabilities, when known, include `cloudWake` and `backgroundWake`.

`backgroundReady` can influence the wake strategy but never overrides trust or capability gates.

**Chunk size (automatic Ultra-Fast):** files use 4 MiB chunks when they are ≥ 50 MiB or when the existing Ultra-Fast preference is set, provided the negotiated `maxChunkSize` allows it. Otherwise they use 1 MiB. Text, OTP and images always use 1 MiB. Every size uses the same authenticated encrypted frame.

**Never downgrade.** There is no fallback to raw TCP, unauthenticated TCP, BLE payloads, plaintext or Firebase payload transport. If no authenticated data-plane path becomes available, the transfer fails with `peer_unreachable` (or `wake_failed`).

## 3. Trust and capability gates

Checked in this order before a payload socket is opened:

1. Trust: `revoked` → `peer_revoked`; any phase that is not `trusted` / `localSetupPending` / `localReady` / `backgroundReady` → `peer_untrusted`.
2. Pairing key available → else `key_unavailable`.
3. Local policy. Android allows all coordinator sends; callers keep their existing sync toggles. Mac applies the existing `syncFromMac` preference to every outbound kind, as the previous file and clipboard paths did. Failure → `policy_blocked`.
4. Negotiated capabilities exist for *this* peer (another peer's are no authority) → else authenticate/renegotiate, then `not_negotiated`.
5. `tcpV2` transport negotiated → else `protocol_incompatible`.
6. Content capability: text→`text`; OTP→`otp`+`text`; image→`image`; file→`file`, or `largeFile` when > 128 MiB. Missing → `capability_unsupported`.
7. Size ≤ negotiated `maxFrameSize` (text/OTP/image) or `maxFileSize` (files) → else `payload_too_large`.

Trust is re-checked:
- after endpoint resolution,
- after authentication,
- at the capability gate,
- immediately before the first payload byte (`PayloadListener.onPayloadStarted`).

Revocation fails every active transfer with `peer_revoked`; queued transfers never start.

`PeerCapabilityStore` remains the single capability authority. The coordinator reads it through a `CapabilityPort`:
- Android reads `negotiatedFor(peerId)`.
- macOS reads a thread-safe snapshot that the main-actor store updates.

## 4. Renegotiation after restart

Negotiated capabilities are memory-only, so they are lost when either app restarts.

- **Android restart:** the first send enters `authenticating`, which runs the existing authenticated setup exchange (`TcpSetupVerification.verify`). If trust is `trusted` and has never been local-ready, success advances it through the existing `markLocalReady` path.
- **Mac restart:** only the phone can initiate setup. The Mac's authenticated BLE `ping` (sent before every Mac→phone transfer) makes Android call `CrossivaTransfers.refreshNegotiation`. That call is rate-limited to once per 10 s and runs only for a trusted peer. The Mac's `authenticating` step waits up to 8 s for the authenticated result.

No wire format, HKDF context, HMAC, replay or setup rule changed.

## 5. Cloud wake (payload-free)

```
coordinator ─ WakeRequest(peerRef digest, reason) ─► platform WakePort
  → read pairings/{pairingId} (authoritative membership) → WakeRequestPolicy.fields
  → Firestore wakeRequests/{requestId}: {requestId (128-bit nonce = doc ID), pairingId,
       sourceUid == auth.uid, targetUid (the other member), region, reason: "transfer",
       version: 1, timestamp == request.time}
  → Function notifyPeerWake (retry: true):
       region == this project's descriptor region · fresh (≤ 60 s old, ≤ 10 s ahead)
       · caller and target are the two members of the same ACTIVE pairing
       · delivery claim per requestId (duplicate → no-op) · per-sender throttle (3 s)
       · resolveTokenRoute (Canada issuer, correctly scoped, ≤ 30 days old)
       → FCM {type: "peer_wake"} → delete request
  → receiver: Android restarts BLE control (MacPushForegroundService) + refreshNegotiation;
              Mac ensures the TCP v2 listener and BLE receiver are running. Nothing is fetched.
```

**Rules:**
- Clients can only create a wake request. They must be a member of an active two-member pairing, writing as themselves, to the other member of that pairing.
- The document has exactly the eight fields above, under a hex nonce ID that cannot be overwritten.
- Clients can never read, list, update or delete one.
- `wakeDeliveries` and `wakeThrottle` are Function-only.

**FCM send failures:**

| Failure | Handling |
|---|---|
| `token_invalid` | The token is removed, and only if it is still the one that failed |
| `cloud_unavailable` | The claim is released and the event retried, until the request is stale |
| anything else | Finishes without retry |

**Logs:** `WAKE_DELIVERY id=<8> outcome=<…> code=<…>` only. Never tokens, UIDs or pairing IDs.

**Not yet live:** source, unit tests (`functions/test/wake.test.js`) and emulator tests only. Deployment order and IAM are in `FUNCTIONS_DEPLOYMENT_READINESS.md`.

## 6. Retry, cancellation, recovery, errors

See `CROSSIVA_TRANSFER_LIFECYCLE.md` §5–§8. Summary:
- **Retries:** bounded (3 attempts, 500 ms → 1 s backoff) and only before the first payload byte.
- **Cancellation:** terminal in every non-commit state, and never corrupts a destination.
- **Restart:** closes in-flight transfers as `failed(interrupted)`. Nothing auto-resumes, because no peer declares `resumableTransfer`.
- **Errors:** every platform, BLE, Firebase, file and coordinator error maps to one stable `CrossivaError` code (`CROSSIVA_ERROR_MODEL.md`). The coordinator maps raw port errors inside its retry loop, so retry policy only ever sees domain codes.

## 7. Receive side

Inbound journal records are created only after the TCP v2 header MAC, timestamp, direction and replay checks pass. Unauthenticated traffic never enters the journal. Completion requires all of:
- every chunk authenticated (AES-GCM, index/session-bound);
- the byte count matching exactly;
- for files, the destination commit succeeding.

| Platform | Staging | Commit |
|---|---|---|
| Android | MediaStore entry with `IS_PENDING=1` (hidden) | `IS_PENDING=0` update must affect exactly one row |
| macOS | hidden `.<uuid>.crossiva-partial` in the destination directory (`0600`, `O_EXCL`, `O_NOFOLLOW`) | `fsync`, then `renamex_np(RENAME_EXCL)` to the first free sanitized name (never clobbers); disk-write errors fail the transfer instead of crashing |

A partial, unverified file is never visible under its final name.

### 7.1 Mac active-client state

`CrossivaServer.hasActiveClient` is now true only while at least one inbound connection whose TCP v2 header authenticated is still open. It is tracked by `ActiveClientTracker` and used to hold off app sleep.

| Event | Effect |
|---|---|
| Raw socket accepted | tracked, never active |
| Header verified (MAC, timestamp, direction, replay) | that connection becomes active |
| Disconnect, failure, cancellation or completion | the connection is removed (`NWConnection` state `.cancelled`/`.failed`) |
| Server `start`/`stop`, revocation or loss of trust (`CrossivaServer.onTrustChanged`) | every tracked connection is cancelled, a new generation starts, and the setup flag is cleared |

**Stale callbacks:**
- A late authentication or close from a closed connection, or from an older generation, is ignored.
- The published value is always re-read from the tracker, never captured, so out-of-order main-queue delivery cannot revive it.

## 8. Security invariants (enforced by tests)

- Payload is never sent before authenticated negotiation, or to an untrusted or revoked peer.
- Payload is never sent over anything but TCP v2.
- A cloud wake contains no content. `WakeRequest` has no content field; the rules and the Function reject extra fields.
- No plaintext or cloud fallback; no silent retry across transports.
- Logs are structured safe events (`CROSSIVA_OBSERVABILITY.md`). Values can only be enum constants, numbers, flags, truncated transfer IDs or code-defined reason tokens, so they never contain content, OTPs, file names, keys, MACs, tokens, UIDs, or pairing or peer IDs. Secret-feed tests on both platforms prove it.
- The journal persists metadata only; the peer is stored as a SHA-256 digest prefix.

## 9. Simulation strategy

Both platforms ship a deterministic fake-transport harness:
- Android: `TransferSimulation`
- Mac: `TransferSim` in `PolicyTests`

It provides:
- a virtual clock and sleeper, so backoff and wake waits run instantly;
- scripted endpoint resolution (latency, unreachable, wake-delayed reachability);
- scripted authentication (verified, unverified/bad HMAC, incompatible, slow → timeout);
- scripted payload faults before and after the first byte (disconnect, timeout, auth, replay, integrity, I/O);
- wake success, failure and delay, plus cancellation gates;
- an event log for ordering assertions.

On top of the harness:
- **Android loopback test:** `CoordinatorWireIntegrationTest` runs the production `AndroidTransferWire` over real loopback TCP against the real TCP v2 verifier.
- **Seeded property tests:** random lifecycle walks and randomized fault runs.
- **Shared fixture:** asserted by both languages, so both state machines stay identical.

## 10. Remaining physical validation

None of this replaces two-device testing:
- Mac↔Android transfers over real Wi-Fi and BLE, including the new TCP-only small-text path. That path adds a BLE round trip compared with the old single BLE notify.
- Renegotiation-on-ping after a restart of either app.
- `peer_wake` delivery after deploying the `wakeRequests` rules and the `notifyPeerWake` Function to each regional project.
- Large-file 4 MiB chunking throughput.
- Mac atomic commit to the user-chosen download folder, including security-scoped and external volumes.
- Android MediaStore commit, and cancellation from notifications.
- Background/doze behaviour.
- `hasActiveClient` and sleep prevention during real transfers, disconnects and revocation.
- OTP relay delivery after the tightened `notifications` rule is deployed, including that older Android builds' OTPs still fit.
- The effect of denying `clipboardItems` creates on older app versions, once those rules are deployed.
