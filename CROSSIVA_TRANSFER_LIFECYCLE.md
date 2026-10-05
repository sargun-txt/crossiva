# Crossiva transfer lifecycle

Authoritative source: `protocol/transfer-lifecycle-v1.json`. Kotlin
(`TransferLifecycleParityTest`) and Swift (`runTransferCoordinatorTests`) assert their
implementations against it.

## 1. Transfer journal

Each transfer has a stable, immutable `transferId` (random UUID). The journal is metadata only:

| Field | Meaning |
|---|---|
| `transferId` | random, non-secret |
| `peerRef` | first 8 bytes of SHA-256(peer ID), hex — never the raw identity |
| `direction` | `outbound` / `inbound` |
| `contentKind` | `text` / `otp` / `image` / `file` |
| `declaredSize` | plaintext bytes |
| `transport` | `none` until sending, then `tcpV2` |
| `state` | see §2 |
| `createdAt`, `updatedAt`, `startedAt`, `completedAt` | epoch ms |
| `retryCount` | automatic retries taken |
| `failureCode` | stable code (§7), set on `failed`/`cancelled` |
| `integrityVerified` | true only for inbound transfers whose every chunk authenticated and whose commit succeeded |
| `resumeSupported` | always false (no peer negotiates `resumableTransfer`) |
| `payloadStarted` | true once the first authenticated payload byte was about to be written |
| `bytesTransferred` | progress (in memory; persisted with the next state change) |

**Never persisted:**
- clipboard text, OTP values or file contents;
- encryption keys, HMACs or pairing secrets;
- dedupe keys, which are per-process HMACs held in memory only.

**Storage:**
- Android: `SharedPreferences` (`crossiva_transfer_journal`).
- macOS: `UserDefaults` (`crossiva_transfer_journal_v1`).
- Both keep at most 200 records, pruning the oldest terminal ones.
- Malformed or future-version journals are ignored rather than trusted.

## 2. States

```
outbound: queued → validating → connecting ─┬─────────────→ negotiating → sending → verifying → completed
                                            ├→ wakingPeer → connecting
                                            └→ authenticating → negotiating
inbound:  receiving → verifying ─┬─ committing → completed     (files)
                                 └─ completed                  (text / OTP / image)
any non-terminal (except committing) → failed | cancelled ;  committing → completed | failed
```

| State | Entered when |
|---|---|
| queued | `send()` accepted (outbound) |
| validating | trust, key and policy checks, and the known-capability gate |
| wakingPeer | no local endpoint and wake permitted; one payload-free wake |
| connecting | resolving the authenticated local endpoint (also the target of retries) |
| authenticating | no negotiated capabilities for this peer: authenticated setup exchange |
| negotiating | capability and limit gate against the negotiation result |
| sending | authenticated TCP v2 stream in progress |
| receiving | inbound, created only after a verified TCP v2 header |
| verifying | outbound: payload flushed; inbound: all chunks authenticated and byte count exact |
| committing | inbound file: fsync plus atomic no-clobber publish |
| completed / failed / cancelled | terminal |

**Transitions are authoritative:**
- Every transition goes through `TransferJournal.transition`.
- Repeating the current state is an idempotent no-op.
- Any unlisted edge is rejected and logged as `TRANSFER_STATE_REJECTED`; the record is left unchanged.
- **Terminal states are final.** For example, `completed→sending`, `failed→verifying`, `cancelled→completed` and `completed→failed` are all rejected.
- `committing` cannot be cancelled, because a rename either lands or fails.

The only "backwards" edges are the retry edges `authenticating→connecting` and `sending→connecting`. The coordinator uses them only while `payloadStarted == false`.

## 3. Start gates

Before any payload socket is opened, all of these must hold:
- the peer is trusted and not revoked;
- the key is available and local policy allows the send;
- authenticated negotiated capabilities exist for this peer and include `tcpV2` and the content capability;
- the declared size is within the negotiated limit.

Order and codes: `CROSSIVA_TRANSPORT_ARCHITECTURE.md` §3. A known-unsupported item fails in `validating` before any I/O or wake.

## 4. Completion criteria

- **Outbound `completed`:** every declared byte was written over authenticated TCP v2 and the stream closed cleanly. Without negotiated receipts the sender cannot confirm delivery, so `integrityVerified` stays false. Integrity is enforced by the receiver.
- **Inbound `completed`:** every chunk opened under AES-GCM with index/session-bound AAD, `received == declared`, and for files the atomic commit succeeded. Only then is `integrityVerified = true`.

A destination file is never visible under its final name before this point.

## 5. Retry policy

**Retryable:**
- `peer_unreachable`, `connection_timeout`, `transient_disconnect` and `wake_failed`;
- `not_negotiated` (renegotiation may succeed).

**Non-retryable:**
- `peer_untrusted`, `peer_revoked`, `key_unavailable` and `policy_blocked`;
- `capability_unsupported`, `payload_too_large` and `protocol_incompatible`;
- `authentication_failed` (bad HMAC, stale timestamp, wrong direction or session), `replay_rejected` and `integrity_failed`;
- `io_failed`, `interrupted` and `unknown`.

**Rules:**
- **Bounded:** at most 3 attempts. Backoff is 500 ms, then 1 s (×2, capped at 4 s, deterministic). A step timeout (20 s by default) bounds endpoint resolution and authentication.
- **Pre-payload only:** once `payloadStarted` is true, any retryable fault becomes `interrupted` and the transfer fails. Nothing is ever auto-resent after bytes left, so a transfer can't be delivered twice.
- **Fresh state per attempt:** each attempt resolves a fresh endpoint and builds a new TCP v2 header (new session ID and timestamp). Authentication or session state is never reused.
- **Late results ignored:** a result arriving after its step timed out is discarded with the cancelled step.
- **Wake retries:** each attempt may request one wake, bounded by the same retry budget.

## 6. Duplicate suppression

- **Dedupe key:** an HMAC (per-process random key) of the kind plus an identity: the bytes for text and OTPs, or source path, size and name for files.
- **Window:** a key held by a transfer inside 1.5 s returns the existing `transferId` (`SendTicket.duplicate = true`) instead of starting another transfer. This covers UI double taps, delayed or duplicate callbacks, lifecycle restarts, a wake racing BLE, and repeated network callbacks.
- **Atomic start:** check, create and bind happen under one lock, so simultaneous starts produce exactly one transfer.
- **Release:** a failed or cancelled transfer releases its key immediately, so an explicit retry is a new transfer. A completed transfer keeps the key until the window expires.
- **Distinct sends are never merged.** Different content, or the same content after the window, starts a new transfer.
- **Serialization:** transfers run one at a time (negotiated `maxConcurrentTransfers = 1`). Distinct sends are queued, never dropped.

## 7. Failure taxonomy

`peer_untrusted`, `peer_revoked`, `key_unavailable`, `policy_blocked`, `not_negotiated`,
`capability_unsupported`, `payload_too_large`, `peer_unreachable`, `wake_failed`,
`connection_timeout`, `transient_disconnect`, `authentication_failed`, `protocol_incompatible`,
`replay_rejected`, `integrity_failed`, `io_failed`, `cancelled`, `interrupted`, `unknown`.

**TCP v2 codec errors** map through the shared `frameErrorMapping`:
- protocol/format errors → `protocol_incompatible`;
- bad MAC, wrong direction, stale timestamp, bad key or wrong setup session → `authentication_failed`;
- replay → `replay_rejected`;
- chunk length/index/authentication errors or a source size mismatch → `integrity_failed` (on the sender, a size mismatch maps to `io_failed`);
- truncated stream → `interrupted`.

**Socket errors:**
- refused or no route → `peer_unreachable`;
- timeout → `connection_timeout`;
- other I/O → `transient_disconnect`, which becomes `interrupted` after payload start.

UI code maps codes to user text (Android `LocalSyncManager.userMessage`) and never shows raw exceptions.

## 8. Cancellation and recovery

**Cancellation:**
- **Where:** `cancel(transferId)` works in `queued`, `validating`, `wakingPeer`, `connecting`, `authenticating`, `negotiating`, `sending`, `receiving` and `verifying`.
- **Effect:** it cancels the coroutine/task, which closes the socket/`NWConnection` and the source stream, stops retries, and records terminal `cancelled`.
- **Late callbacks:** anything surfacing after cancellation (closed socket, aborted stream, a wake or socket callback) is recorded as `cancelled`, never `failed`. Callbacks arriving later find a terminal record and change nothing.
- **Inbound cancellation:** removes the staging file or pending MediaStore entry and never touches other transfers or committed files.

**Revocation:**
- the trust hook fails every active transfer with `peer_revoked`, then cancels its task;
- the dedupe state is cleared;
- queued transfers never start, and new sends fail at `validating`.

**Restart:** `reconcileAfterRestart()` runs once at process start.
- Terminal records are untouched.
- Every non-terminal record becomes `failed(interrupted)`.
- There is no auto-resume, because no peer negotiates `resumableTransfer`. An interrupted transfer is never reported as completed.
- Reconciliation is idempotent.

## 9. Observability

```
TRANSFER_STATE id=<8 chars> old=<state> new=<state> reason=<code>
TRANSFER_STATE_REJECTED id=… old=… new=… reason=…
TRANSPORT_SELECTED id=… data=tcpV2 chunk=<bytes> woke=<bool>
TRANSFER_RETRY id=… attempt=<n> code=<failure>
TRANSFER_FAILED id=… code=<failure>
TRANSFER_DUPLICATE_SUPPRESSED id=…
```

None of these lines contains content, OTPs, file names, keys, MACs, pairing IDs or peer IDs.

## 10. Test coverage map

| Area | Android | macOS |
|---|---|---|
| Fixture parity: states, every legal/illegal edge, terminal idempotency, retry edges, taxonomy, retry constants, gate/wake/chunk vectors, frame mapping | `TransferLifecycleParityTest` | `runTransferCoordinatorTests` |
| Journal: persistence, metadata-only, malformed input, pruning, inbound verify/commit, restart | `TransferJournalTest` | same suite |
| Functional, security and race simulations | `PeerTransportCoordinatorTest` | `runCoordinatorSimulations` |
| Property tests: random walks, randomized fault runs | `TransferJournalTest` | same suite |
| Real wire: loopback TCP v2, plaintext absent, payload callback before first byte, wrong key, replay, cancel mid-stream, unreachable | `CoordinatorWireIntegrationTest` | — (wire covered by TCP v2 vectors) |
| Atomic commit: hidden staging, no-clobber, traversal rejected | MediaStore path (device) | `runTransferCoordinatorTests` |
| Data-plane source guards | `DataPlaneInvariantTest` | `runDataPlaneInvariantChecks` |
| Wake control plane | — | Functions `routing.test.js`; Firestore emulator `wakeRequests` suite |
