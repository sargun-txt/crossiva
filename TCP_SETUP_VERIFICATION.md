# Authenticated local TCP setup

Setup now performs a request/response on the Mac TCP listener, rather than treating a zero-byte TCP connection or BLE wakeup as authentication.

## Wire addition

- `setup_probe`: type `0x05`, Android → Mac (`0x01`).
- `setup_ack`: type `0x06`, Mac → Android (`0x02`).
- Both reuse the existing CLS2 version 2 fixed prefix (46 bytes) and HMAC (32 bytes).
- `totalSize=0`, `chunkSize=1024`, `nameLen=0`; no payload chunks, filenames, clipboard data, or pairing secret.
- Probe session ID is freshly random (16 bytes). Ack copies that ID, has its own timestamp, and authenticates its distinct type/direction with the existing pairing-key-derived auth key.
- Existing HKDF context, header layout, transfer type values, encryption and wire fixtures remain unchanged.
- Mac checks structure, HMAC, timestamp and its existing replay cache before replying. Android checks structure, HMAC, timestamp, ack type/direction, the outstanding session ID, and its ack replay cache.

## State and failure behavior

- Failed TCP connect: **Mac not reachable**.
- Connected but invalid, absent, truncated, wrong-session or timed-out ack: **Secure connection could not be verified**.
- Verified ack: **Secure local connection established**.
- The setup call has 5-second connect/read timeouts. Cancellation of onboarding prevents its result from advancing a newer setup attempt.
- Mac setup UI uses `setupVerified`, set only after an authenticated/replay-checked probe and successful ack write completion. BLE presence, empty TCP sockets and ordinary transfers cannot set it.
- Setup control verification works independently of the clipboard receive preference; ordinary transfers retain that preference check.
- No zero-byte fallback. Old clients continue using existing transfer frames, but both updated clients are required for this new setup exchange. An older Mac rejects the new control type, causing updated Android setup to fail closed.

## Verification

Shared synthetic probe/ack vectors live in `protocol/tcp-v2-setup-test-vectors.properties`. Kotlin and Swift assert the exact same bytes. Android socket tests cover valid exchange, missing ack timeout, closed socket, forged/stale/wrong-session ack, and distinct connection/authentication errors. Both suites reject bad MAC, replay, stale timestamp, wrong direction and incomplete controls. Existing transfer and legacy-rejection tests continue to run.

Mac setup completion-policy tests cover raw accept, unauthenticated completion, missing/failed ack, valid completion and ordinary-transfer rejection. Android socket-result tests exercise the result used by its setup UI. A physical two-device retest remains required. No signing, deployment or trust reset is part of this change.
