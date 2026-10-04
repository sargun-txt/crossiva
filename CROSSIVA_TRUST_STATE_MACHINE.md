# Crossiva trust and readiness state machine

This model is shared conceptually by Android and macOS. Connectivity is evidence about a transport, never evidence of trust.

## Previous-state inventory and mapping

| Previous source | Platform | Kind | New authority or signal |
|---|---|---|---|
| `is_paired`, pairing ID, peer ID/name | Android encrypted preferences | durable | Versioned `TrustRecord`; legacy consistent records migrate to `trusted` |
| encryption key preference | Android Keystore-backed encrypted preferences | durable secret | Secure key material; record stores only its key reference |
| `PairingManager.isPaired` | macOS published boolean | derived | Read-only compatibility projection of `trustPhase.isTrusted` |
| Keychain `current_pairing_id` and encryption key | macOS Keychain | durable identity/secret | Versioned `TrustRecord` plus Keychain reference; secret stays in Keychain |
| `is_setup_complete` | macOS UserDefaults | legacy durable flag | Deterministically migrates to at most `localReady`, never `backgroundReady` |
| `PairingManager.isSetupComplete` | macOS published boolean | derived | Read-only projection of `trustPhase.isLocalReady` |
| Firestore proof evaluation | both | security result | `verifyProof`; membership write/read alone cannot advance trust |
| Firestore membership/listener availability | both | cloud signal | Restore validation or availability signal; never creates trust |
| BLE scan/GATT/pair-presence | both | transient transport | `discoverable` / `pairingRequested`; cannot verify proof or trust |
| QR visibility/navigation booleans | both | UI presentation | UI state only; `qrPresented` is transient and never persisted |
| TCP listener/socket accepted/reachable | both | transient transport | Observability only; cannot advance trust/readiness |
| authenticated `setup_probe` / matching `setup_ack` | both | security exchange | `localSetupPending` → `localReady` only after all v2 checks succeed |
| Mac `setupVerified` | macOS server | transient diagnostic | UI now derives readiness from authoritative `trustPhase` |
| FCM token registration | Android | cloud readiness result | `localReady` → `backgroundReady` only after authenticated token write succeeds |
| listener readiness, retry state, navigation state | both | transient/UI | Never persisted |

## State model

Durable phases are `unpaired`, `proofVerified`, `trusted`, `localReady`, `backgroundReady`, and `revoked`. Transient phases are `discoverable`, `pairingRequested`, `qrPresented`, and `localSetupPending`.

- `proofVerified` records that cryptographic pairing proof succeeded but trust has not yet been committed.
- `trusted` requires a valid pairing ID, peer identity, and secure key reference.
- `localReady` implies `trusted` and a verified authenticated TCP v2 setup exchange.
- `backgroundReady` implies `localReady` and verified background/cloud registration.
- `revoked` is fail-closed. Only cleanup/reset may return it to `unpaired`; fresh pairing must traverse all gates again.

Transient transport state remains in BLE/TCP components. UI presentation remains in SwiftUI/Compose navigation. Neither is serialized in the trust record.

## Legal transitions

| From | Event/guard | To |
|---|---|---|
| `unpaired` | discovery UI starts | `discoverable` |
| `discoverable` | pre-pair BLE presence write is received/confirmed | `pairingRequested` |
| `pairingRequested` | QR is actually presented | `qrPresented` |
| `qrPresented` | pairing proof or authenticated local QR possession verifies | `proofVerified` |
| `proofVerified` | required membership/local pairing commit succeeds | `trusted` |
| `trusted` | authenticated setup exchange begins | `localSetupPending` |
| `localSetupPending` | authenticated ack matches probe session/direction and passes timestamp/replay/HMAC checks | `localReady` |
| `localReady` | required background service/FCM registration succeeds | `backgroundReady` |
| `proofVerified`, `trusted`, `localSetupPending`, `localReady`, `backgroundReady` | explicit/remote revocation | `revoked` |
| `revoked` | secure local cleanup completes | `unpaired` |

Every unlisted transition is rejected as a no-op. BLE connect/disconnect, raw TCP accept, reachability, network loss, Firestore availability, FCM failure, invalid proof, invalid ack, duplicates, and delayed messages cannot elevate state. Revocation during setup or transfer wins; stale completions cannot advance `revoked`.

## Persistence and migration

The version-1 record contains pairing ID, peer identity/name, durable phase, protocol version, creation/update timestamps, region, and a key reference. It never contains cryptographic material. Android stores it inside Keystore-backed encrypted preferences. macOS stores it in UserDefaults while the referenced key and pairing ID remain protected by Keychain.

Legacy migration is deterministic and idempotent:

- An unpaired legacy record becomes `unpaired`.
- A paired record with pairing ID, peer identity, and accessible key becomes `trusted`.
- macOS `is_setup_complete=true` may restore only `localReady`; it cannot claim background readiness.
- Missing/inconsistent identity or key material becomes `revoked`.
- Transient phases never restore; attempting to restore one becomes `revoked`.
- Writes are synchronous/atomic at the preference layer. The old compatibility keys remain until the versioned record is written; existing secure-store migrations retain their read-back-before-delete behavior.

## UI derivation

- `unpaired` / `discoverable`: discovery/onboarding.
- `pairingRequested` / `qrPresented`: QR pairing.
- `proofVerified` / `trusted` / `localSetupPending`: setup progress.
- `localReady`: local-sync ready.
- `backgroundReady`: fully ready.
- `revoked`: reconnect/reset guidance.

Screens may keep navigation animation state, but must not infer trust from a BLE connection, socket acceptance, Firestore snapshot, or listener state.

## Safe observability

Transitions log only `TRUST_STATE old=X new=Y reason=...`. Logs never include pairing IDs, peer IDs, secrets, keys, HMACs, OTPs, or clipboard data.
