# Crossiva authenticated capability negotiation

## Manifest schema

`CapabilityManifest` is a versioned, canonical JSON document containing `schemaVersion`, `appVersion`, `platform`, `protocolVersion`, transport/content/feature sets, numeric limits, mandatory security declarations, and `requiredCapabilities`. It contains no pairing material, credentials, identifiers, or user content. Schema and app versions evolve independently.

Current names are:

- Transports: `bleControl`, `tcpV2`, `cloudWake`
- Content: `text`, `otp`, `image`, `file`, `largeFile`
- Optional features: `clipboardHistory`, `semanticOtp`, `shareExtension`, `backgroundWake`, `compression`, `resumableTransfer`, `transferReceipts`
- Limits: `maxFrameSize`, `maxChunkSize`, `maxFileSize`, `maxConcurrentTransfers`
- Security: `tcpV2Required`, `bleV2Required`, `replayProtection`, `authenticatedSetup`

Unknown JSON fields are ignored. An unknown entry in `requiredCapabilities` fails compatibility. Shared canonical fixtures live in `protocol/capability-v1/`.

## Authenticated exchange and trust integration

Negotiation uses the existing CLS2 setup exchange in this order:

`trusted → localSetupPending → authenticated setup_probe(manifest) / setup_ack(manifest) → negotiate → localReady`

The canonical manifest bytes occupy the setup control header's authenticated metadata field. The existing header HMAC covers them, the setup messages retain direction, timestamp, replay, and session checks, and the acknowledgement remains bound to the probe session. There is no plaintext or legacy fallback. BLE advertisements are never capability authority.

This order makes one authenticated round trip prove both local setup and the fresh peer manifest. A socket accept, Firestore state, BLE presence, cached value, malformed manifest, or incompatible manifest cannot create trust or readiness.

## Negotiation and compatibility

Optional sets use intersection. Limits use the minimum of both peers. Thus every negotiated capability is a subset of local and remote support. Missing optional features disable only their operation.

Both peers must declare protocol 2 and satisfy every mandatory requirement:

- `security.tcpV2Required` requires `tcpV2` transport.
- `security.bleV2Required` requires `bleControl` transport.
- replay protection and authenticated setup must be declared.

A v1/plaintext claim, mandatory mismatch, unknown required capability, malformed document, bad HMAC, replay, wrong direction/session, or stale timestamp fails setup and reports an update/security incompatibility. No downgrade is attempted.

## Cache invalidation

Negotiated state is memory-only security state, bound to peer identity and replaced only by a fresh authenticated setup exchange. It is cleared on new pairing and revocation. Process restart, app update, schema/protocol change, and peer change therefore require renegotiation. Cached data is never accepted as proof of trust or used to complete setup. After a restart, the transfer coordinator renegotiates through this same authenticated exchange before any payload (see `CROSSIVA_TRANSPORT_ARCHITECTURE.md` §4).

## Readiness, UI, and transfer gates

UI reads negotiated availability through `PeerCapabilityStore`; it does not inspect advertisements or infer parity. Unsupported transfers fail before opening or writing a payload socket. Text, image, file, large-file, OTP, and wake paths must check their corresponding negotiated capability. File size and chunk limits use the negotiated minima.

`backgroundReady` requires successful cloud registration/listener readiness plus negotiated `cloudWake` and `backgroundWake`. A peer without background wake can remain securely `localReady`; other negotiated features continue to work. Unsupported actions return a specific update/unsupported-feature message rather than a reachability error.
