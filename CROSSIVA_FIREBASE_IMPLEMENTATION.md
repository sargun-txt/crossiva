# Crossiva Canada-default runtime migration — 2026-10-03

## Implementation

Canada is the default FirebaseApp on both platforms. Android default config is `android/app/google-services.json`; Mac default config is `mac/Crossiva/GoogleService-Info.plist`. Both are real Canadian exports, gitignored and private. No API keys were transcribed into tracked source.

US and India are named `CrossivaUS` / `CrossivaIN` apps for Auth/Firestore. Android loads real ignored regional JSON assets. Mac loads real ignored regional plist resources. Each loader verifies the selected project and package/bundle identifier; unknown or mismatched configs fail closed. Canadian Auth/Firestore use the default app explicitly. Mac region remains fixed until relaunch, preserving existing selection/restart behavior. Saved regional selections are preserved; a fresh installation defaults to Canada.

Android messaging uses `FirebaseMessaging.getInstance()` for the Canadian default app only. Mac messaging also remains on the default Canadian app. Token records distinguish the regional `authProjectId`/UID from the Canada `projectId` issuer. Regional Functions route push through a named Canada Admin app using ADC; regional Firestore stays on the deployment project. No secondary Messaging instance is created.

Country mapping: Canada -> CA, United States -> US, India -> IN; other countries retain the non-India US mapping. Existing country-picker layout/assets are unchanged; Canada status/flag is now correct.

## Files changed for this pass

- `.gitignore`; `tools/prepare_firebase_configs.py`
- Android owned package: `FirebaseRegion.kt`, `CloudAuth.kt`, `FcmTokenPolicy.kt`, `FCMTokenManager.kt`, `DeviceManager.kt`, `FirestoreManager.kt`, `MainActivity.kt`, `CrossivaApp.kt`, `LocationHelper.kt`, `RegionConfig.kt.example`
- Android tests: `FirebaseRegionTest.kt`, `FcmTokenPolicyTest.kt`
- Mac: `FirebaseRegion.swift`, `FirebaseManager.swift`, `FCMTokenManager.swift`, `ProductIdentity.swift`, `QRGen.swift`, `RegionConfig.swift.example`, `PolicyTests/main.swift`
- `firebase/firestore.rules`, `firebase/rules-tests/firestore.rules.test.mjs`
- `functions/routing.js`, `functions/test/routing.test.js`
- `CROSSIVA_MIGRATION.md`, this report
- Private runtime copies: Canadian default exports, regional JSON assets/plists, `RegionConfig.kt`, `RegionConfig.swift` (all ignored).

`python3 tools/prepare_firebase_configs.py` validates the private exports and prepares runtime copies/loader sources. `--check` verifies equality without writing. Credentials remain in ignored config files, never in tracked loader code. Original private exports remain intact.

## Validation

- Real Android `:app:testDebugUnitTest`: 73 tests, zero failures/errors, including regional selection, FCM policy, TCP/BLE v2, pairing proof and OTP tests.
- Real Android `:app:assembleDebug`: succeeded with Canadian default and real US/IN assets.
- Real Xcode Debug build: Crossiva scheme/target; Crossiva.app and share extension compiled/linked successfully. `CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO`; no app/release signing. Real CA/US/IN plists present in built resources.
- Mac standalone policy/security/regional checks: 354/354 passed. Three ad-hoc signing fixture checks omitted because signing is outside scope; positive real-signature verification exercised an existing Android Studio.app without modifying/signing it.
- Functions routing: 14/14 passed.
- Firestore local emulator: 23/23 passed using demo-crossiva; no live data operations/deployment.
- Real config validator passed; bundled US/IN Android assets and all Mac plist project IDs verified.
- TCP/BLE codecs, pairing-proof code and Mac file-receiving policy match security checkpoint byte-for-byte (Android package declaration excepted).
- `git diff --check` passed; index unchanged/empty. Collected API keys absent from tracked working files; all runtime credential paths are gitignored.

No device pairing/transfers, live Auth sign-in, Firestore writes, or FCM delivery were exercised. Builds and emulator/unit checks are not live functionality certification.

## Rules and approval-only deployment commands

The repository retains authenticated membership, addressed proof-based joining, no stored pairing secret, member-only clipboard/notification access, user-owned token writes and no client token reads/enumeration. The token validator runs for both create/update and pins the Canada issuer, known regional Auth project and server timestamp. Admin SDK access is validated separately by Functions routing.

I've set up prototype Security Rules to keep the data in Firestore safe. They are designed to be secure for authenticated pairing membership, proof-based joins, user-owned token writes, and denied token reads. However, you should review and verify them before broadly sharing your app. If you'd like, I can help you harden these rules.

All live project rules remain deny-all. The following commands are prepared, NOT executed. Run from the repository root only after explicit approval:

```sh
npx -y firebase-tools@latest deploy --only firestore:rules --project crossiva-dev-ca --config firebase/firebase.json
npx -y firebase-tools@latest deploy --only firestore:rules --project crossiva-dev-us --config firebase/firebase.json
npx -y firebase-tools@latest deploy --only firestore:rules --project crossiva-dev-in --config firebase/firebase.json
```

## Exact remaining IAM / Functions work

The caller is the runtime service account for `notifyPairedDevice` in each regional deployment, not a user account, deployer or guessed project service agent. The actual US/IN account emails cannot yet be identified: read-only Functions v2 API queries returned HTTP403 API disabled/never used for both projects. No API was enabled. Confirm the actual `serviceConfig.serviceAccountEmail` after separately approved provisioning, or explicitly select owned runtime accounts before deployment.

Grant only those confirmed senders permission in the target project `crossiva-dev-ca`. Minimum send permission: `cloudmessaging.messages.create`; a custom role containing only that permission is the minimum scope. The documented predefined FCM role is `roles/firebasecloudmessaging.admin`. Review existing CA runtime permissions separately before adding a grant. Never grant Owner/Editor or generate private keys.

Official references: https://firebase.google.com/docs/cloud-messaging/send/admin-sdk ; https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages/send ; https://docs.cloud.google.com/iam/docs/roles-permissions/firebasecloudmessaging

Each Function deployment needs these server environment values from the real Canada Android registration:
- `ANDROID_PUSH_SENDER_ID=396960243483`
- `ANDROID_PUSH_APP_ID=1:396960243483:android:15f1549586b8ee8cd6bdbe`

No Functions deployment, IAM mutation, API enablement, billing change or service-account key generation occurred.

## Remaining blockers / follow-ups

- Live deny-all rules block cloud pairing/sync until the reviewed deployment is approved.
- Functions APIs/provisioning, actual runtime account selection and CA send permission remain pending approval. Functions are not deployed by this pass.
- Physical Android + Mac local sync validation still required before cloud validation.
- Mac device push validation needs appropriate Apple signing/APNs setup; this build is unsigned and is not a release.
- India project database remains `nam5` (US multi-region). This is a data-residency/deployment follow-up only; database not recreated/migrated.
- No deployments, production mutations, publishing, notarization, credential commits, or new commits/staging in this pass.

## Working-tree diff and status

The snapshot includes the earlier uncommitted software-identity migration. Deleted old Android paths and untracked owned paths represent source moves; ordinary `git diff --stat` does not include untracked replacements/new files, so its deletion total is not net source removal.

```text
 .gitignore                                         |    5 +
 CODE_OF_CONDUCT.md                                 |    2 +-
 README.md                                          |   57 +-
 android/app/build.gradle.kts                       |    4 +-
 .../example/crossiva/ExampleInstrumentedTest.kt    |   31 -
 android/app/src/main/AndroidManifest.xml           |    8 +-
 .../main/java/com/bunty/crossiva/AesGcmCipher.kt   |   96 --
 .../java/com/bunty/crossiva/AndroidTcpReceiver.kt  |  489 -------
 .../java/com/bunty/crossiva/AppFloatingToolbar.kt  |  197 ---
 .../java/com/bunty/crossiva/AppUpdateInstaller.kt  |  170 ---
 .../main/java/com/bunty/crossiva/BLEConnector.kt   |  252 ----
 .../src/main/java/com/bunty/crossiva/BLEScanner.kt |  195 ---
 .../java/com/bunty/crossiva/BleControlProtocol.kt  |  314 -----
 .../java/com/bunty/crossiva/BluetoothScreen.kt     |  497 -------
 .../java/com/bunty/crossiva/CameraQRScanner.kt     |  284 ----
 .../com/bunty/crossiva/CancelTransferReceiver.kt   |   26 -
 .../main/java/com/bunty/crossiva/CrossivaApp.kt    |  118 --
 .../main/java/com/bunty/crossiva/CrossivaNavBar.kt |  164 ---
 .../main/java/com/bunty/crossiva/CrossivaSender.kt |  233 ---
 .../crossiva/ClipboardAccessibilityService.kt      |  483 -------
 .../com/bunty/crossiva/ClipboardGhostActivity.kt   |  450 ------
 .../src/main/java/com/bunty/crossiva/CloudAuth.kt  |  115 --
 .../java/com/bunty/crossiva/CloudPairingAuth.kt    |   99 --
 .../src/main/java/com/bunty/crossiva/Connection.kt |  279 ----
 .../com/bunty/crossiva/ConnectionDiagnostics.kt    |  309 ----
 .../java/com/bunty/crossiva/ConnectionRouteCard.kt |  105 --
 .../java/com/bunty/crossiva/DashboardScreen.kt     |  307 ----
 .../main/java/com/bunty/crossiva/DashboardState.kt |   15 -
 .../java/com/bunty/crossiva/DashboardViewModel.kt  |   86 --
 .../src/main/java/com/bunty/crossiva/DeviceCard.kt |  136 --
 .../main/java/com/bunty/crossiva/DeviceManager.kt  |  618 --------
 .../com/bunty/crossiva/DiagnosticConsoleScreen.kt  |  207 ---
 .../com/bunty/crossiva/EmailOTPListenerService.kt  |  362 -----
 .../java/com/bunty/crossiva/FCMTokenManager.kt     |  108 --
 .../main/java/com/bunty/crossiva/FcmTokenPolicy.kt |   54 -
 .../java/com/bunty/crossiva/FirestoreManager.kt    |  681 ---------
 .../java/com/bunty/crossiva/GithubUpdateChecker.kt |  182 ---
 .../src/main/java/com/bunty/crossiva/HapticUtil.kt |   16 -
 .../main/java/com/bunty/crossiva/HelperUtils.kt    |   92 --
 .../main/java/com/bunty/crossiva/HistoryScreen.kt  |  307 ----
 .../src/main/java/com/bunty/crossiva/Homescreen.kt | 1222 ----------------
 .../main/java/com/bunty/crossiva/LandingScreen.kt  |  469 -------
 .../main/java/com/bunty/crossiva/LocalNetwork.kt   |  443 ------
 .../java/com/bunty/crossiva/LocalSyncManager.kt    |  857 -----------
 .../main/java/com/bunty/crossiva/LocationHelper.kt |   88 --
 .../com/bunty/crossiva/MacPushForegroundService.kt |  122 --
 .../java/com/bunty/crossiva/MacPushReceiver.kt     |  385 -----
 .../main/java/com/bunty/crossiva/MainActivity.kt   |  556 --------
 .../main/java/com/bunty/crossiva/MeshBackground.kt |  194 ---
 .../bunty/crossiva/MyFirebaseMessagingService.kt   |  184 ---
 .../main/java/com/bunty/crossiva/NavigationTab.kt  |    9 -
 .../java/com/bunty/crossiva/NotificationHelper.kt  |  162 ---
 .../java/com/bunty/crossiva/OTPListeningService.kt |  285 ----
 .../com/bunty/crossiva/OTPNotificationService.kt   |  155 --
 .../main/java/com/bunty/crossiva/PairingPage.kt    |  454 ------
 .../src/main/java/com/bunty/crossiva/Permission.kt |  650 ---------
 .../java/com/bunty/crossiva/PermissionHelper.kt    |   82 --
 .../main/java/com/bunty/crossiva/Permissionpage.kt |  592 --------
 .../main/java/com/bunty/crossiva/QRScanScreen.kt   |  462 ------
 .../java/com/bunty/crossiva/QuickActionsGrid.kt    |   88 --
 .../java/com/bunty/crossiva/RecentActivityList.kt  |  159 ---
 .../com/bunty/crossiva/RegionConfig.kt.example     |   34 -
 .../java/com/bunty/crossiva/Secrets.kt.example     |    5 -
 .../java/com/bunty/crossiva/SettingsRepository.kt  |   38 -
 .../main/java/com/bunty/crossiva/ShareActivity.kt  |  128 --
 .../com/bunty/crossiva/ShareTransferService.kt     |  209 ---
 .../java/com/bunty/crossiva/SyncControlsCard.kt    |  164 ---
 .../src/main/java/com/bunty/crossiva/SyncMode.kt   |  813 -----------
 .../java/com/bunty/crossiva/TcpFrameProtocol.kt    |  410 ------
 .../app/src/main/java/com/bunty/crossiva/Theme.kt  |  127 --
 .../main/java/com/bunty/crossiva/ToolbarItem.kt    |    8 -
 .../bunty/crossiva/UpdateNotificationManager.kt    |  390 -----
 .../java/com/bunty/crossiva/UrlAllowlistManager.kt |  130 --
 .../src/main/java/com/bunty/crossiva/WakeupPing.kt |  412 ------
 .../java/com/bunty/crossiva/db/HistoryEntity.kt    |   12 -
 .../com/bunty/crossiva/db/HistoryRepository.kt     |   78 -
 .../main/java/com/bunty/crossiva/newhomescreen.kt  | 1485 --------------------
 android/app/src/main/res/values-night/themes.xml   |    2 +-
 android/app/src/main/res/values/strings.xml        |    4 +-
 android/app/src/main/res/values/themes.xml         |    6 +-
 .../main/res/xml/accessibility_service_config.xml  |    2 +-
 .../com/bunty/crossiva/BleControlProtocolTest.kt   |  227 ---
 .../bunty/crossiva/CrossivaSenderTransferTest.kt   |  112 --
 .../com/bunty/crossiva/CloudPairingAuthTest.kt     |   82 --
 .../java/com/bunty/crossiva/FcmTokenPolicyTest.kt  |   80 --
 .../bunty/crossiva/OTPNotificationServiceTest.kt   |   94 --
 .../com/bunty/crossiva/TcpFrameProtocolTest.kt     |  315 -----
 .../test/java/com/bunty/crossiva/TcpTestSupport.kt |  101 --
 .../java/com/example/crossiva/ExampleUnitTest.kt   |   22 -
 android/settings.gradle.kts                        |    2 +-
 firebase/firestore.rules                           |   25 +-
 firebase/rules-tests/firestore.rules.test.mjs      |   24 +-
 functions/routing.js                               |   18 +-
 functions/test/routing.test.js                     |   47 +-
 mac/Crossiva.xcodeproj/project.pbxproj             |   48 +-
 .../xcshareddata/xcschemes/Crossiva.xcscheme       |    6 +-
 mac/Crossiva/BLEDiscover.swift                     |    2 +-
 mac/Crossiva/Crossiva.entitlements                 |    2 +-
 mac/Crossiva/CrossivaApp.swift                     |    6 +-
 mac/Crossiva/CrossivaServer.swift                  |   16 +-
 mac/Crossiva/ClipboardManager.swift                |    2 +-
 mac/Crossiva/FCMTokenManager.swift                 |    5 +-
 mac/Crossiva/Final.swift                           |    8 +-
 mac/Crossiva/FirebaseManager.swift                 |   42 +-
 mac/Crossiva/HomeScreen.swift                      |    2 +-
 mac/Crossiva/KeychainHelper.swift                  |    2 +-
 mac/Crossiva/LandingScreen.swift                   |    2 +-
 mac/Crossiva/MacDiagnosticConsole.swift            |    2 +-
 mac/Crossiva/MacUpdateManager.swift                |   13 +-
 mac/Crossiva/PairingManager.swift                  |    4 +-
 mac/Crossiva/QRCodeGenerator.swift                 |    2 +-
 mac/Crossiva/QRGen.swift                           |   10 +-
 mac/Crossiva/RegionConfig.swift.example            |   38 +-
 mac/Crossiva/SecurityScopedResourceManager.swift   |    2 +-
 mac/Crossiva/SplashScreen.swift                    |    2 +-
 mac/Crossiva/UpdatePolicy.swift                    |   10 +-
 mac/Crossiva/UpdateStager.swift                    |    4 +-
 mac/Crossiva/UpdateWindow.swift                    |    8 +-
 mac/Crossiva/WakeupReceiver.swift                  |   10 +-
 mac/Crossiva/history.swift                         |    2 +-
 .../Base.lproj/ShareViewController.xib             |    2 +-
 mac/CrossivaShare/CrossivaShare.entitlements       |    2 +-
 mac/CrossivaShare/Info.plist                       |    2 +-
 mac/CrossivaShare/SharedViewController.swift       |    8 +-
 mac/PolicyTests/UpdatePolicyTests.swift            |   82 +-
 mac/PolicyTests/main.swift                         |   11 +-
 126 files changed, 310 insertions(+), 21424 deletions(-)
```

```text
 M .gitignore
 M CODE_OF_CONDUCT.md
 M README.md
 M android/app/build.gradle.kts
 D android/app/src/androidTest/java/com/example/crossiva/ExampleInstrumentedTest.kt
 M android/app/src/main/AndroidManifest.xml
 D android/app/src/main/java/com/bunty/crossiva/AesGcmCipher.kt
 D android/app/src/main/java/com/bunty/crossiva/AndroidTcpReceiver.kt
 D android/app/src/main/java/com/bunty/crossiva/AppFloatingToolbar.kt
 D android/app/src/main/java/com/bunty/crossiva/AppUpdateInstaller.kt
 D android/app/src/main/java/com/bunty/crossiva/BLEConnector.kt
 D android/app/src/main/java/com/bunty/crossiva/BLEScanner.kt
 D android/app/src/main/java/com/bunty/crossiva/BleControlProtocol.kt
 D android/app/src/main/java/com/bunty/crossiva/BluetoothScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/CameraQRScanner.kt
 D android/app/src/main/java/com/bunty/crossiva/CancelTransferReceiver.kt
 D android/app/src/main/java/com/bunty/crossiva/CrossivaApp.kt
 D android/app/src/main/java/com/bunty/crossiva/CrossivaNavBar.kt
 D android/app/src/main/java/com/bunty/crossiva/CrossivaSender.kt
 D android/app/src/main/java/com/bunty/crossiva/ClipboardAccessibilityService.kt
 D android/app/src/main/java/com/bunty/crossiva/ClipboardGhostActivity.kt
 D android/app/src/main/java/com/bunty/crossiva/CloudAuth.kt
 D android/app/src/main/java/com/bunty/crossiva/CloudPairingAuth.kt
 D android/app/src/main/java/com/bunty/crossiva/Connection.kt
 D android/app/src/main/java/com/bunty/crossiva/ConnectionDiagnostics.kt
 D android/app/src/main/java/com/bunty/crossiva/ConnectionRouteCard.kt
 D android/app/src/main/java/com/bunty/crossiva/DashboardScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/DashboardState.kt
 D android/app/src/main/java/com/bunty/crossiva/DashboardViewModel.kt
 D android/app/src/main/java/com/bunty/crossiva/DeviceCard.kt
 D android/app/src/main/java/com/bunty/crossiva/DeviceManager.kt
 D android/app/src/main/java/com/bunty/crossiva/DiagnosticConsoleScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/EmailOTPListenerService.kt
 D android/app/src/main/java/com/bunty/crossiva/FCMTokenManager.kt
 D android/app/src/main/java/com/bunty/crossiva/FcmTokenPolicy.kt
 D android/app/src/main/java/com/bunty/crossiva/FirestoreManager.kt
 D android/app/src/main/java/com/bunty/crossiva/GithubUpdateChecker.kt
 D android/app/src/main/java/com/bunty/crossiva/HapticUtil.kt
 D android/app/src/main/java/com/bunty/crossiva/HelperUtils.kt
 D android/app/src/main/java/com/bunty/crossiva/HistoryScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/Homescreen.kt
 D android/app/src/main/java/com/bunty/crossiva/LandingScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/LocalNetwork.kt
 D android/app/src/main/java/com/bunty/crossiva/LocalSyncManager.kt
 D android/app/src/main/java/com/bunty/crossiva/LocationHelper.kt
 D android/app/src/main/java/com/bunty/crossiva/MacPushForegroundService.kt
 D android/app/src/main/java/com/bunty/crossiva/MacPushReceiver.kt
 D android/app/src/main/java/com/bunty/crossiva/MainActivity.kt
 D android/app/src/main/java/com/bunty/crossiva/MeshBackground.kt
 D android/app/src/main/java/com/bunty/crossiva/MyFirebaseMessagingService.kt
 D android/app/src/main/java/com/bunty/crossiva/NavigationTab.kt
 D android/app/src/main/java/com/bunty/crossiva/NotificationHelper.kt
 D android/app/src/main/java/com/bunty/crossiva/OTPListeningService.kt
 D android/app/src/main/java/com/bunty/crossiva/OTPNotificationService.kt
 D android/app/src/main/java/com/bunty/crossiva/PairingPage.kt
 D android/app/src/main/java/com/bunty/crossiva/Permission.kt
 D android/app/src/main/java/com/bunty/crossiva/PermissionHelper.kt
 D android/app/src/main/java/com/bunty/crossiva/Permissionpage.kt
 D android/app/src/main/java/com/bunty/crossiva/QRScanScreen.kt
 D android/app/src/main/java/com/bunty/crossiva/QuickActionsGrid.kt
 D android/app/src/main/java/com/bunty/crossiva/RecentActivityList.kt
 D android/app/src/main/java/com/bunty/crossiva/RegionConfig.kt.example
 D android/app/src/main/java/com/bunty/crossiva/Secrets.kt.example
 D android/app/src/main/java/com/bunty/crossiva/SettingsRepository.kt
 D android/app/src/main/java/com/bunty/crossiva/ShareActivity.kt
 D android/app/src/main/java/com/bunty/crossiva/ShareTransferService.kt
 D android/app/src/main/java/com/bunty/crossiva/SyncControlsCard.kt
 D android/app/src/main/java/com/bunty/crossiva/SyncMode.kt
 D android/app/src/main/java/com/bunty/crossiva/TcpFrameProtocol.kt
 D android/app/src/main/java/com/bunty/crossiva/Theme.kt
 D android/app/src/main/java/com/bunty/crossiva/ToolbarItem.kt
 D android/app/src/main/java/com/bunty/crossiva/UpdateNotificationManager.kt
 D android/app/src/main/java/com/bunty/crossiva/UrlAllowlistManager.kt
 D android/app/src/main/java/com/bunty/crossiva/WakeupPing.kt
 D android/app/src/main/java/com/bunty/crossiva/db/HistoryEntity.kt
 D android/app/src/main/java/com/bunty/crossiva/db/HistoryRepository.kt
 D android/app/src/main/java/com/bunty/crossiva/newhomescreen.kt
 M android/app/src/main/res/values-night/themes.xml
 M android/app/src/main/res/values/strings.xml
 M android/app/src/main/res/values/themes.xml
 M android/app/src/main/res/xml/accessibility_service_config.xml
 D android/app/src/test/java/com/bunty/crossiva/BleControlProtocolTest.kt
 D android/app/src/test/java/com/bunty/crossiva/CrossivaSenderTransferTest.kt
 D android/app/src/test/java/com/bunty/crossiva/CloudPairingAuthTest.kt
 D android/app/src/test/java/com/bunty/crossiva/FcmTokenPolicyTest.kt
 D android/app/src/test/java/com/bunty/crossiva/OTPNotificationServiceTest.kt
 D android/app/src/test/java/com/bunty/crossiva/TcpFrameProtocolTest.kt
 D android/app/src/test/java/com/bunty/crossiva/TcpTestSupport.kt
 D android/app/src/test/java/com/example/crossiva/ExampleUnitTest.kt
 M android/settings.gradle.kts
 M firebase/firestore.rules
 M firebase/rules-tests/firestore.rules.test.mjs
 M functions/routing.js
 M functions/test/routing.test.js
 M mac/Crossiva.xcodeproj/project.pbxproj
 M mac/Crossiva.xcodeproj/xcshareddata/xcschemes/Crossiva.xcscheme
 M mac/Crossiva/BLEDiscover.swift
 M mac/Crossiva/Crossiva.entitlements
 M mac/Crossiva/CrossivaApp.swift
 M mac/Crossiva/CrossivaServer.swift
 M mac/Crossiva/ClipboardManager.swift
 M mac/Crossiva/FCMTokenManager.swift
 M mac/Crossiva/Final.swift
 M mac/Crossiva/FirebaseManager.swift
 M mac/Crossiva/HomeScreen.swift
 M mac/Crossiva/KeychainHelper.swift
 M mac/Crossiva/LandingScreen.swift
 M mac/Crossiva/MacDiagnosticConsole.swift
 M mac/Crossiva/MacUpdateManager.swift
 M mac/Crossiva/PairingManager.swift
 M mac/Crossiva/QRCodeGenerator.swift
 M mac/Crossiva/QRGen.swift
 M mac/Crossiva/RegionConfig.swift.example
 M mac/Crossiva/SecurityScopedResourceManager.swift
 M mac/Crossiva/SplashScreen.swift
 M mac/Crossiva/UpdatePolicy.swift
 M mac/Crossiva/UpdateStager.swift
 M mac/Crossiva/UpdateWindow.swift
 M mac/Crossiva/WakeupReceiver.swift
 M mac/Crossiva/history.swift
 M mac/CrossivaShare/Base.lproj/ShareViewController.xib
 M mac/CrossivaShare/CrossivaShare.entitlements
 M mac/CrossivaShare/Info.plist
 M mac/CrossivaShare/SharedViewController.swift
 M mac/PolicyTests/UpdatePolicyTests.swift
 M mac/PolicyTests/main.swift
?? CA_FIREBASE_READINESS.md
?? CROSSIVA_FIREBASE_IMPLEMENTATION.md
?? CROSSIVA_MIGRATION.md
?? IN_FIREBASE_READINESS.md
?? US_FIREBASE_READINESS.md
?? android/app/src/androidTest/java/com/singheverything/crossiva/ExampleInstrumentedTest.kt
?? android/app/src/main/java/com/singheverything/crossiva/AesGcmCipher.kt
?? android/app/src/main/java/com/singheverything/crossiva/AndroidTcpReceiver.kt
?? android/app/src/main/java/com/singheverything/crossiva/AppFloatingToolbar.kt
?? android/app/src/main/java/com/singheverything/crossiva/AppUpdateInstaller.kt
?? android/app/src/main/java/com/singheverything/crossiva/BLEConnector.kt
?? android/app/src/main/java/com/singheverything/crossiva/BLEScanner.kt
?? android/app/src/main/java/com/singheverything/crossiva/BleControlProtocol.kt
?? android/app/src/main/java/com/singheverything/crossiva/BluetoothScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/CameraQRScanner.kt
?? android/app/src/main/java/com/singheverything/crossiva/CancelTransferReceiver.kt
?? android/app/src/main/java/com/singheverything/crossiva/CrossivaApp.kt
?? android/app/src/main/java/com/singheverything/crossiva/CrossivaNavBar.kt
?? android/app/src/main/java/com/singheverything/crossiva/CrossivaSender.kt
?? android/app/src/main/java/com/singheverything/crossiva/ClipboardAccessibilityService.kt
?? android/app/src/main/java/com/singheverything/crossiva/ClipboardGhostActivity.kt
?? android/app/src/main/java/com/singheverything/crossiva/CloudAuth.kt
?? android/app/src/main/java/com/singheverything/crossiva/CloudPairingAuth.kt
?? android/app/src/main/java/com/singheverything/crossiva/Connection.kt
?? android/app/src/main/java/com/singheverything/crossiva/ConnectionDiagnostics.kt
?? android/app/src/main/java/com/singheverything/crossiva/ConnectionRouteCard.kt
?? android/app/src/main/java/com/singheverything/crossiva/DashboardScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/DashboardState.kt
?? android/app/src/main/java/com/singheverything/crossiva/DashboardViewModel.kt
?? android/app/src/main/java/com/singheverything/crossiva/DeviceCard.kt
?? android/app/src/main/java/com/singheverything/crossiva/DeviceManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/DiagnosticConsoleScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/EmailOTPListenerService.kt
?? android/app/src/main/java/com/singheverything/crossiva/FCMTokenManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/FcmTokenPolicy.kt
?? android/app/src/main/java/com/singheverything/crossiva/FirebaseRegion.kt
?? android/app/src/main/java/com/singheverything/crossiva/FirestoreManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/GithubUpdateChecker.kt
?? android/app/src/main/java/com/singheverything/crossiva/HapticUtil.kt
?? android/app/src/main/java/com/singheverything/crossiva/HelperUtils.kt
?? android/app/src/main/java/com/singheverything/crossiva/HistoryScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/Homescreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/LandingScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/LocalNetwork.kt
?? android/app/src/main/java/com/singheverything/crossiva/LocalSyncManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/LocationHelper.kt
?? android/app/src/main/java/com/singheverything/crossiva/MacPushForegroundService.kt
?? android/app/src/main/java/com/singheverything/crossiva/MacPushReceiver.kt
?? android/app/src/main/java/com/singheverything/crossiva/MainActivity.kt
?? android/app/src/main/java/com/singheverything/crossiva/MeshBackground.kt
?? android/app/src/main/java/com/singheverything/crossiva/MyFirebaseMessagingService.kt
?? android/app/src/main/java/com/singheverything/crossiva/NavigationTab.kt
?? android/app/src/main/java/com/singheverything/crossiva/NotificationHelper.kt
?? android/app/src/main/java/com/singheverything/crossiva/OTPListeningService.kt
?? android/app/src/main/java/com/singheverything/crossiva/OTPNotificationService.kt
?? android/app/src/main/java/com/singheverything/crossiva/PairingPage.kt
?? android/app/src/main/java/com/singheverything/crossiva/Permission.kt
?? android/app/src/main/java/com/singheverything/crossiva/PermissionHelper.kt
?? android/app/src/main/java/com/singheverything/crossiva/Permissionpage.kt
?? android/app/src/main/java/com/singheverything/crossiva/ProductIdentity.kt
?? android/app/src/main/java/com/singheverything/crossiva/QRScanScreen.kt
?? android/app/src/main/java/com/singheverything/crossiva/QuickActionsGrid.kt
?? android/app/src/main/java/com/singheverything/crossiva/RecentActivityList.kt
?? android/app/src/main/java/com/singheverything/crossiva/RegionConfig.kt.example
?? android/app/src/main/java/com/singheverything/crossiva/Secrets.kt.example
?? android/app/src/main/java/com/singheverything/crossiva/SettingsRepository.kt
?? android/app/src/main/java/com/singheverything/crossiva/ShareActivity.kt
?? android/app/src/main/java/com/singheverything/crossiva/ShareTransferService.kt
?? android/app/src/main/java/com/singheverything/crossiva/SyncControlsCard.kt
?? android/app/src/main/java/com/singheverything/crossiva/SyncMode.kt
?? android/app/src/main/java/com/singheverything/crossiva/TcpFrameProtocol.kt
?? android/app/src/main/java/com/singheverything/crossiva/Theme.kt
?? android/app/src/main/java/com/singheverything/crossiva/ToolbarItem.kt
?? android/app/src/main/java/com/singheverything/crossiva/UpdateNotificationManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/UrlAllowlistManager.kt
?? android/app/src/main/java/com/singheverything/crossiva/WakeupPing.kt
?? android/app/src/main/java/com/singheverything/crossiva/db/HistoryEntity.kt
?? android/app/src/main/java/com/singheverything/crossiva/db/HistoryRepository.kt
?? android/app/src/main/java/com/singheverything/crossiva/newhomescreen.kt
?? android/app/src/test/java/com/singheverything/crossiva/BleControlProtocolTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/CrossivaSenderTransferTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/CloudPairingAuthTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/ExampleUnitTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/FcmTokenPolicyTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/FirebaseRegionTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/OTPNotificationServiceTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/TcpFrameProtocolTest.kt
?? android/app/src/test/java/com/singheverything/crossiva/TcpTestSupport.kt
?? mac/Crossiva/FirebaseRegion.swift
?? mac/Crossiva/ProductIdentity.swift
?? tools/prepare_firebase_configs.py
```
