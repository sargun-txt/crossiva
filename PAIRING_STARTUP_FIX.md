# Retained pairing state and main-thread Firebase startup

## A. Why pairedBefore=true

PairingManager initializes isPaired from the existence of current_pairing_id in Keychain OR UserDefaults. Read-only inspection found Keychain pairing ID pWrIiNS7hf86FetWBUhN under service com.singheverything.crossiva.encryption, account current_pairing_id. UserDefaults no longer contains the ID (consistent with migration to Keychain), retains paired_device_name "Sargun's S26 Ultra", and has no is_setup_complete flag. This is retained pairing/incomplete-setup state. It is not proof the stored trust is invalid, so it must not be silently discarded.

## B. Why QR was missing

Physical logs establish Android delivery, Mac receipt and successful presence parsing. WakeupReceiver deliberately returns before onDeviceConnected when PairingManager.isPaired is true. ContentView routes to the dashboard only when both isPaired AND isSetupComplete are true; therefore Discoverable can coexist with retained pairing state and the presence guard suppresses QR. This explains the missing QR independently of the unrelated splash navigation warning.

The existing secure behavior is preserved: unauthenticated presence cannot reset or establish trust. Discoverable now shows an explicit retained-pair alert with Keep existing pairing or Unpair and show QR. Only the latter calls the existing clearPairing workflow, including authenticated remote deletion when applicable and existing local cleanup. QR presentation waits until the reset has updated the paired state. No ad hoc key deletion or automatic reset was introduced; no live unpair was performed.

Blocked presence now logs pairing ID/device/setup state and handler/presentation state after handling, including qrSuppressed=true and trustReset=false. No keys/proofs/authentication material are logged.

## C. Firebase startup

The old App initializer skipped FirebaseManager in local mode, while FirebaseManager.init lazily configured default/regional apps. A later background access could therefore first invoke configure on the TCP queue and cause AppKit access from Messaging swizzling.

FirebaseManager.startOnMainThread is now called at the start of the SwiftUI App initializer and idempotently in applicationDidFinishLaunching. Its main-thread sequence configures and validates the CA default, configures/validates the selected US/IN secondary when needed, and eagerly prepares Auth/Firestore clients before pairing restoration, clipboard monitoring or TCP/BLE startup. FirebaseManager.init no longer calls FirebaseApp.configure; it requires preconfigured apps and asserts main-thread initialization. Regional selection and Canada Messaging issuer are unchanged.

Official Firebase setup guidance explicitly requires delegate adaptation plus disabled swizzling for SwiftUI, including NSApplicationDelegateAdaptor. The app has the adaptor, Messaging/notification delegates and manual APNs mapping; manual notification-receipt forwarding was completed in AppKit/UN callbacks. FirebaseAppDelegateProxyEnabled=false is supplied through source mac/Crossiva/Info.plist and verified as a boolean in the built app. Xcode ignored the earlier custom generated setting, so the explicit plist is referenced by both Debug and Release; generated standard app metadata is retained.

This is documented manual integration, not merely suppression of Main Thread Checker. An initial automatic approval rejection was resolved by verifying and compiling the complete manual integration before retrying the plist change; the subsequent action was approved.

References:
- https://firebase.google.com/docs/ios/setup
- https://firebase.google.com/docs/cloud-messaging/ios/receive-messages

## Validation / retest

Android unit tests 80/80 and assembleDebug pass (including regional tests). Mac real-config unsigned Debug build passes. Mac standalone policy tests 377/377 pass (three existing signing fixtures omitted), including fresh/retained pairing presentation, explicit-reset state followed by presence, presence-only trust boundary, main-thread startup ordering/idempotency and existing region mappings. State-policy tests do not claim a live Keychain/remote reset integration test.

Built plist confirms FirebaseAppDelegateProxyEnabled=false and bundle identifier com.singheverything.crossiva. git diff --check passes. No deployments, IAM changes, Firestore/routing changes, signing, commits or pushes.

Physical retest needs the new Mac build under the existing signing/Keychain configuration. Choose Unpair and show QR explicitly before fresh pairing. Check startupReady=true/mainThread=true before background use, then pairedAfter=false/qrAfter=true and QRGenScreen appeared. No live warning-free physical launch was claimed in this pass.

Artifacts:
- Android: /Users/sargun/Documents/singhsync/android/app/build/outputs/apk/debug/app-debug.apk
- Mac: /private/tmp/crossiva-endpoint-derived/Build/Products/Debug/Crossiva.app (unsigned)
