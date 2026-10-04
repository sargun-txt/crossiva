# Endpoint readiness fix and clipboard index

## Established causes

Physical-device evidence showed authenticated BLE device-info advertising 192.168.1.150:8765 while listenerReady=false; the actual dynamic IPv4 listener was 192.168.1.150:63423 and reachable from R5GL123RZXX. The failure was a provisional endpoint, not LAN/firewall reachability. 63423 is not hardcoded in production.

The live clipboardItems query failure was FAILED_PRECONDITION / SDK code 9, not PERMISSION_DENIED: pairingId equality, timestamp descending, limit 1 requires a composite index.

## Minimal endpoint change

- CrossivaServer starts with no port (0), and exposes readyTcpPort only when its current NWListener is ready and has a valid bound port. Obsolete listener state callbacks cannot mark a replacement listener ready.
- BLE device-info reads return insufficientResources until that gate passes; no fallback/default endpoint is encoded. Once ready, the envelope contains the actual NWListener port. Long GATT reads still use one cached envelope to preserve authentication.
- Android's existing v2 verifier/replay gate runs before endpoint parsing or cache updates. Missing, failed or unauthenticated reads no longer substitute the persisted endpoint.
- Authenticated endpoint receipt updates persisted IP/port and the in-memory endpoint immediately. Onboarding forces fresh reads, retries unavailable/pre-ready reads and remains pending; leaving the screen cancels the job. It reports TCP unreachability only after probing an authenticated ready endpoint.
- Wire formats, HMAC/HKDF identifiers, replay protection and request correlation are unchanged. Debug logs remain limited to endpoint and request metadata.

## Verified index requirement

Read-only structured queries matching the live query shape were issued against all three existing STANDARD/(default) databases. A synthetic filter value avoided reading pairing content; no documents were written. All three returned generated index creation requirements. Decoding each generated protobuf confirmed COLLECTION scope and these exact fields:

- pairingId ASCENDING
- timestamp DESCENDING
- __name__ DESCENDING

firebase/firestore.indexes.json contains that index. firebase/firebase.json references it. A narrow .gitignore exception makes this non-secret index configuration eligible for source control. firebase/firestore.rules is unchanged.

Index-only deployment commands, prepared but NOT executed:

```sh
npx -y firebase-tools@latest deploy --only firestore:indexes --project crossiva-dev-ca --config firebase/firebase.json
npx -y firebase-tools@latest deploy --only firestore:indexes --project crossiva-dev-us --config firebase/firebase.json
npx -y firebase-tools@latest deploy --only firestore:indexes --project crossiva-dev-in --config firebase/firebase.json
```

Wait for the index to become READY in each project and rerun the client query before claiming the cloud error is resolved. Emulator rules tests do not enforce production composite-index requirements.

## Navigation warning

ContentView places SplashScreen outside NavigationStack. SplashScreen's LandingScreenAnimatedContent has a navigationDestination presenting QRGenScreen, so this overlay produces the warning. Active onboarding instead follows LandingScreen's own NavigationStack -> SyncMode -> BLEDiscover -> QRGenScreen. BLEDiscover moves to QR when the central connects; local QR moves to WiFiConnect only on authenticated pairing_ack/handshake. completeLocalPairing sets isSetupComplete=false, and ContentView does not replace onboarding with the dashboard until setup is complete.

No evidence ties the ignored splash destination to the physical Bluetooth transition. Navigation was not changed because the user requested a fix only if relevance was confirmed. The observed immediate transition still requires a navigation-specific reproduction if it persists after the endpoint fix.

## Tests/builds

- Android: 76/76 unit tests, assembleDebug passed with existing real Firebase configuration.
- Mac: unsigned real-config Xcode Debug build passed.
- Mac standalone protocol/security/endpoint checks: 361/361 passed; existing no-signing updater fixture variant used (three signing fixtures omitted).
- Firestore emulator: 23/23 tests passed; no rule changes.
- Endpoint cases: not-ready/nil/default/zero ports suppressed; actual dynamic ports after ready/restart accepted; authenticated ready endpoint replaces stale 8765; invalid/HMAC-rejected endpoint remains unavailable; no endpoint is classified as pending rather than unreachable.
- git diff --check passed. User's existing project.pbxproj changes were not modified.

## Physical-device artifacts

Android APK: /Users/sargun/Documents/singhsync/android/app/build/outputs/apk/debug/app-debug.apk

Mac app: /private/tmp/crossiva-endpoint-derived/Build/Products/Debug/Crossiva.app

The new fix builds were not installed/launched on physical devices in this pass. The phone's previously installed diagnostic build is older. Mac artifact is unsigned; use the existing Xcode signing configuration for the physical run to preserve sandbox/Keychain identity. No signing, Functions deployment, IAM mutation, index deployment, staging, commit or push occurred.
