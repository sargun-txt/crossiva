# BLE Connect -> QR presentation

## Exact source trace

Android PairingPage Connect click resets BLEConnector, stops scanning and calls BLEConnector.connect(context, foundDevice.address). After service discovery and display-only name read, continueHandshake writes the exact existing {"type":"pair"} bytes to C11C5AC2-0001-1000-8000-00805F9B34FB.

Old code used WRITE_TYPE_NO_RESPONSE, ignored the API's initiation result, called succeed() immediately, then succeed closed GATT and emitted Connected. PairingPage observes Connected and navigates to Scan QR. This proves the old UI was not evidence of successful presence delivery; immediate close can cancel/drop a pending write. No physical Mac receipt was captured in this pass, so the observed failure is not claimed definitively reproduced/resolved by source inspection alone.

Mac WakeupReceiver receives/reassembles the wakeup write and passes it through the unchanged MacBleInbound gate. Exact presence yields .presence (not an authenticated .message). On the main queue, only if !PairingManager.isPaired, it invokes onDeviceConnected. BLEDiscover installs that callback onAppear. It sets QR presentation active, resets the temporary BLE pairing UUID, and its navigationDestination presents QRGenScreen. Presence never sets isPaired or installs a pairing key.

## Minimal delivery fix

Use WRITE_TYPE_DEFAULT, supported by the Mac characteristic's existing .write property. Check initiation status and wait for onCharacteristicWrite GATT_SUCCESS before succeed/close/Scan QR. Failure does not advance the Android UI. Late callbacks from old connections are ignored. The ATT response confirms transport delivery only, not trust or authenticated pairing. Exact presence bytes, authenticated v2 formats/HMAC/replay/correlation behavior remain unchanged.

Mac QR presentation boolean is represented by a small testable presence-only state value; existing navigationDestination placement is retained. No screen layout changed.

## Navigation warning

The splash overlay contains LandingScreenAnimatedContent.navigationDestination(QRGenScreen) outside a stack. Active Discoverable is BLEDiscover, reached from LandingScreen's NavigationStack through SyncMode; its QR destination is inside that stack. The existing warning is therefore not proof that BLEDiscover's destination is ignored. No navigation-placement correction was made without live confirmation.

## Safe runtime trace

Android CrossivaPairing logs characteristic UUID, pair-presence type, initiation status and write callback status; transport response expected=true, authenticated ack expected=false. Mac DEBUG CrossivaPairing logs characteristic, recognition/parser status, handler installation/entry, paired boolean before/after, QR boolean before/after, and QRGenScreen onAppear. No envelope bytes, keys, proofs, OTP or clipboard content logged.

Enable Android trace before reproduction:

```sh
adb -s R5GL123RZXX shell setprop log.tag.CrossivaPairing DEBUG
adb -s R5GL123RZXX logcat -v brief CrossivaPairing:D '*:S'
```

Expected evidence: Android initiation succeeds -> Mac receives pair-presence -> Mac handler installed/entered with paired=false -> QR before=false/after=true -> QRGenScreen appeared -> Android write callback success/Scan QR (cross-device logging order can vary because Mac UI work is asynchronous). Missing receipt points to delivery; paired=true suppresses presence; handlerInstalled=false points to view lifecycle; qrAfter=true without onAppear points to presentation.

## Validation and artifacts

Android: 80/80 unit tests; assembleDebug passed. Mac: unsigned real-config Debug build passed; 369/369 standalone protocol/security/presence checks passed (existing three signing fixtures omitted). New tests cover exact Connect payload, rejected initiation, failed write completion, exact Mac recognition, discoverable->QR state, already-paired rejection, non-exact message rejection, and presence-only trust/replay/correlation boundaries. Existing v2 vector/security tests pass.

APK: /Users/sargun/Documents/singhsync/android/app/build/outputs/apk/debug/app-debug.apk
Mac: /private/tmp/crossiva-endpoint-derived/Build/Products/Debug/Crossiva.app (unsigned; use existing physical-test signing configuration to retain platform identity).

New builds are prepared, not installed/launched in this pass. Physical A/B/C receipt/presentation is still to be verified using both new builds. No TCP, Firestore, FCM, Firebase-routing or security-format changes in this pass. No deployments, signing, commits or pushes.
