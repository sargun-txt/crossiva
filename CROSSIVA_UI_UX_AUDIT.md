# Crossiva UI/UX Audit & Redesign Architecture

**Product:** Crossiva by SinghEverything
**Scope:** Android app (`android/app/src/main`) and macOS app (`mac/Crossiva`, `mac/CrossivaShare`)
**Phase:** Audit + information architecture only. No code, resources, assets or navigation were changed.
**Basis:** Static trace of the working tree at `53057a2` plus uncommitted changes, compared file-by-file against the original Crossiva checkout at `/Users/sargun/Documents/Crossiva` (`4a468ba`).

> Line references are to the current working tree. Each "reachable" or "dead" verdict comes from call-site tracing (who calls each composable or view and which routes are navigated to). The apps were not run on a device. Items marked *verify on device* depend on runtime behaviour that static reading can't confirm.

---

## Contents

1. Executive UI assessment
2. Android UI inventory
3. macOS UI inventory
4. Current navigation map
5. Current end-to-end user journeys (A–AC)
6. Duplicate / dead / legacy screens
7. UX problems ranked
8. Proposed Crossiva information architecture
9. Proposed Android screen set
10. Proposed macOS screen set
11. Unified component system
12. State model recommendation
13. Three premium visual directions
14. Privacy / security UX strategy
15. Transfer UX strategy
16. New onboarding flow
17. What should be removed entirely
18. Inherited UI/assets to replace
19. STITCH / FIGMA DESIGN BRIEF
20. Recommended implementation order
21. Estimated files/components affected
22. Confirmation: no code changed

---

## 1. Executive UI assessment

**Summary:** Under the hood, Crossiva has a serious product: authenticated transport, a BLE-gated QR, local-first transfer, and regional cloud routing. On screen, it is still the Crossiva UI with the name changed. Users see the inherited shell, so none of the engineering quality comes through.

Key findings:

1. **The visuals are Crossiva's.** 146 of the 156 visual and resource files compared (app icon, logo, every SVG in `res/raw`, every Lottie, the Mac asset catalog, all README screenshots) are **byte-identical** to the original Crossiva repo. Most layouts and headline copy ("ReImagined the Apple Way", "One Scan. Infinite Sync.", "Just Few Permissions", "You're Connected", "Select your Sync Mode", "Find your Mac") are also inherited verbatim.
2. **The status UI is mostly decoration.** On Android Home, "Connected to {Mac}" shows whenever a pairing record exists. "READY", a fully-filled 13-segment bar, "Wi-Fi" and "HEALTH 100%" are hard-coded or idle defaults (`newhomescreen.kt:380-762`). On Mac, "Health: 100%" is hard-coded (`NewHomeScreen.swift:291`), and the menu bar shows a green dot with "Connected • Ready" whenever a pairing exists (`MenuBarView.swift:441-460`). Users cannot tell whether sync works.
3. **Onboarding has dead ends and self-destructs:**
   - Choosing **Local** on Android **kills the process** on first run (`MainActivity.kt:47-51`, `DeviceManager.setSyncMode`), so the user has to choose Local twice.
   - The Android local-network setup step has **no retry, skip or back** on failure (`LocalNetwork.kt`).
   - The Android permission gate requires all **six** special permissions, with no skip (`Permissionpage.kt`).
   - The Mac can **auto-restart itself** mid-onboarding after location-based region detection (`QRGen.swift:509-545`).
4. **Pairing can be destroyed without confirmation.** Mac's "RePair" quick-action tile clears the pairing immediately (`NewHomeScreen.swift:74-80`). Android's Diagnostics primary button says "Continue to Re-pair" in green *when every check passes*, and clears the pairing locally only, without telling the Mac or deleting the cloud record (`MainActivity.kt:543-550`, `DiagnosticConsoleScreen.kt:168-190`).
5. **Failures are often invisible:**
   - Cloud-fallback approval for large files (`SyncState.PendingCloudApproval`, `LocalSyncManager.kt:558`) only has a dialog on the *onboarding* screen. After setup, a transfer stalls with no UI.
   - Bluetooth permission denial does nothing (`BluetoothScreen.kt:113-119`).
   - Camera denial shows a blank scanner.
   - History "Retry" is a no-op on both platforms.
6. **There are two of everything on both platforms, and some features are lost.** Android has an unreachable 1,222-line `Homescreen.kt` "Settings" page and an unreachable MVVM `DashboardScreen` with five components. The only UI for **Reset pairing with confirmation, permission health, trusted domains and app version** lives in that dead code, so these capabilities currently have no reachable UI. Mac has a dead `HomeScreen.swift`, a live 590×590 `NewHomeScreen` dashboard window, and a menu bar popover that duplicates it.
7. **The Mac doesn't behave like a menu bar utility.** The status item exists only while paired. The dashboard is a fixed 590×590 window. Settings are split across the popover, the dashboard and an onboarding-only screen. There is no Settings window, no launch-at-login, and clicking the menu bar icon sometimes shows the last OTP bubble instead of the menu.
8. **Accessibility and robustness are weak:**
   - Five Android onboarding screens are absolutely positioned from a 412×915 Figma frame and scaled.
   - All Mac screens are fixed 590×590.
   - Most tap targets are bare `clickable` boxes with no role or ripple.
   - Captions are 9–11sp.
   - White text with drop shadows sits on a pale periwinkle gradient.
   - OTPs are revealed by hover only.

**Bottom line:** fixing colours and fonts won't be enough. Crossiva needs a new product-level state model, about 60% fewer screens, honest status, and an IA built around *one paired device + activity + settings*. On Mac, that means a menu-bar-first design with no dashboard window.

---

## 2. Android UI inventory

Legend: **ACTIVE** = reachable in normal use · **CONDITIONAL** = reachable only in some states/flows · **LEGACY** = old-generation UI still wired · **DEAD** = not reachable · **DUPLICATE** = overlaps another live surface · **COMPONENT** = building block only.

### 2.1 Activities & system entry points

| Surface | File | Status | Notes |
|---|---|---|---|
| `MainActivity` (single-activity Compose host) | `MainActivity.kt` | ACTIVE | Start route = `homescreen` if `DeviceManager.isPaired` else `landing`. Applies a 500 ms scale+fade to the whole tree. |
| System splash (`installSplashScreen`) | `MainActivity.kt:76` | ACTIVE | Default Android 12 splash using the inherited launcher icon. |
| `ShareActivity` (transparent) | `ShareActivity.kt` | ACTIVE | Share target for text/images/files. Shows only a Toast, then finishes. **Doesn't check pairing.** |
| `ShareTransferService` (FGS) | `ShareTransferService.kt` | ACTIVE | Notification only: "Crossiva Transfer / Sending file to Mac…". |
| `ClipboardGhostActivity` (transparent, excluded from recents) | `ClipboardGhostActivity.kt` | ACTIVE (invisible) | Background clipboard read/write workaround. Writes "Received from Mac" history. |
| `ClipboardAccessibilityService` | `ClipboardAccessibilityService.kt` | ACTIVE (system UI) | System Accessibility settings entry. Description string in `strings.xml`. |
| `EmailOTPListenerService`, `OTPListeningService` | — | ACTIVE (system) | Notification-listener / SMS receiver. No UI. |
| `MacPushForegroundService` | `MacPushForegroundService.kt:68` | ACTIVE | Persistent notification **"Crossiva is listening"**, which reads like surveillance. |
| `CancelTransferReceiver` | — | ACTIVE | Backs the "Cancel" notification actions. |

### 2.2 Navigation destinations (`CrossivaNavigation`, `MainActivity.kt:170-556`)

| Route | Composable | Status | Notes |
|---|---|---|---|
| `landing` | `LandingScreen` (`LandingScreen.kt`) | CONDITIONAL (unpaired) | Hero logo, "Crossiva / ReImagined the Apple Way", 3 chips, Get Started. Absolute layout. |
| `landing2` | `LandingPage2` | **DEAD** | Route registered but never navigated to. |
| `syncmode` | `SyncModeScreen` + `SyncModeConfirmSheet` | CONDITIONAL | Hybrid vs Local cards + confirm sheet. Local → process kill on first run. |
| `bluetooth` | `BluetoothScreen` | CONDITIONAL | "Find your Mac Nearby", REQUIRED chip, "Enable and Continue" → runtime BLE permissions. Denial = nothing happens. |
| `pairing` | `PairingPage` | CONDITIONAL | BLE scan, horizontally-scrolling Mac cards, CONNECT, CANCEL. Errors as red text. No rescan. |
| `qrscan?startCamera=` | `QRScanScreen` + `CameraQRScanner` | CONDITIONAL | "Pair With your Mac" card, Scan QR, Lottie loading. Camera denied = blank. |
| (dialog on `qrscan`) | "Sync Mode Mismatch" `AlertDialog` | CONDITIONAL | Appears when Mac and phone modes differ. |
| `localnetwork` | `LocalNetworkScreen` + `CloudApprovalDialog` | CONDITIONAL | 3-step progress ("…HTTPS route…" is inaccurate). Auto-advances only on `Success`. **No failure exit.** |
| `connection` | `ConnectionPage` (`Connection.kt`) | CONDITIONAL | Typewriter "You're Connected", Lottie, Continue. Has an `onUnpair` callback wired. |
| `permission` | `PermissionPageScreen` (`Permissionpage.kt`) | CONDITIONAL | 6 sequential permissions, polled every 1 s. **Continue appears only after all six are granted.** |
| `homescreen` | `NewHomeScreen` (`newhomescreen.kt`) | ACTIVE | Two in-memory tabs (Home/History) via `LiquidGlassNavBar`. Not nav routes. |
| `diagnostics` | `DiagnosticConsoleScreen` | ACTIVE | Terminal-style console. The CTA clears pairing → `bluetooth`. |

### 2.3 Inside `NewHomeScreen` (the real "app")

| Element | Status | Notes |
|---|---|---|
| Home tab → `HomeContent` | ACTIVE | 48sp "Home" title; Devices card ("Connected to" + **Re-pair** pill → Diagnostics); Status card (`ConnectionRouteCard`, private copy); 2×2 toggle grid (Sync to Mac, Sync from Mac, OTP Sync, Captures); Quick Actions (Send Test, Send File, **Hotspot → "coming soon"**, **Repair** → Diagnostics). |
| History tab → `HistoryScreen` | ACTIVE | Filter chips All/Text/OTP/Links/Screenshots; list of `HistoryItemCard`; Failed + **Retry (no-op)**. |
| Floating nav `LiquidGlassNavBar` (`AppFloatingToolbar.kt`) | ACTIVE | Lottie icons (`nav_dashboard.json`, `nav_history.json`). |
| Top-right buttons | ACTIVE | "Check for Updates" (shows "App is up to date!" because the update URL is blank, which is false) and **Buy Me a Coffee** (`bmc_logo.png`, no-op because `SUPPORT_URL` is blank). |
| Install-ready banner | CONDITIONAL | Shown when a downloaded APK is waiting. |
| `UpdateAvailableDialog` | CONDITIONAL | Custom M3 dialog in "Crossiva blue". Download progress, Don't remind / Later. **No trusted-domain warning** (the old dialog had one). |
| `RecentSyncsCard` | **DEAD** | Defined; `recentSyncs` is computed but never rendered. |
| `showUpdateDialogOnStart` param | **DEAD** | Passed into `CrossivaNavigation`, never forwarded to `NewHomeScreen`. |

### 2.4 Unreachable UI (dead code)

| File | Lines | What it was | Status |
|---|---|---|---|
| `Homescreen.kt` (`Homescreen`) | 1,222 | Old "Settings" home: Device, Preferences, **System Status w/ Fix buttons**, Actions (Send Test Clipboard, Clear Cloud Clipboard, Test OTP Detection, **Reset Pairing w/ confirm**), **Trusted Domains editor**, version label, update dialog with untrusted-domain warning | LEGACY / DEAD |
| `DashboardScreen.kt` + `DashboardViewModel.kt` + `DashboardState.kt` | 307+86+15 | MVVM dashboard experiment | DEAD |
| `DeviceCard.kt`, `SyncControlsCard.kt`, `QuickActionsGrid.kt`, `RecentActivityList.kt`, `ConnectionRouteCard.kt` | 136+164+88+159+105 | Components only used by `DashboardScreen` | DEAD (COMPONENT) |
| `CrossivaNavBar.kt` | 164 | Earlier nav bar | DEAD |
| `Permission.kt` (`PermissionPage`, `PermissionItem` composable) | 650 | Earlier permission screen (Notification, Accessibility, Overlay, SMS, Photo) | DEAD / DUPLICATE |
| `LandingPage2` | — | Landing variant | DEAD |

≈ **3,100 lines** of unreachable Android UI.

### 2.5 Notification-facing UI (Android)

| Notification | Source | Notes |
|---|---|---|
| "Clipboard Synced / New content received from Mac" | `NotificationHelper.kt:147` | Fires for every received clip, which is noisy. |
| "OTP Detected" + code in body | `NotificationHelper.kt:147` | Code is shown in plain text. Lock-screen visibility needs review. |
| "Crossiva is listening / Ready for Mac clipboard and file pushes" | `MacPushForegroundService.kt:68` | Permanent. Wording sounds like surveillance. |
| "Receiving from Mac — {file} — n% of X MB" + Cancel / "File received — saved to Downloads" / "Transfer Failed" | `AndroidTcpReceiver.kt:422-465` | Good bones. Inconsistent capitalisation. |
| "Sending file to Mac…" / send complete / failed | `ShareTransferService.kt`, `LocalSyncManager` | Title is "Crossiva Transfer". |
| "Crossiva Update Available 🚀" + Install Now / Open Anyway | `UpdateNotificationManager.kt:133-158` | Emoji, "View on GitHub" leftovers. |
| Remote "custom" notification ("We'd love your feedback! 💬") | `UpdateNotificationManager.kt:190-270` | Marketing push channel inherited from Crossiva. |

### 2.6 Toasts used as primary UI

"Local sync selected. Reopen Crossiva and scan the QR code to continue." · "Pairing failed: {exception message}" · "Invalid QR Code" · "Couldn't confirm pairing with Mac over Bluetooth. Continuing — check Bluetooth is on if the Mac screen doesn't advance." · "Sending file to Mac..." · "Sent to Mac via Local Network!" (shown **before** sending completes) · "coming soon" · "App is up to date!" · "Sharing text to Mac…" · "Failed to start background transfer" · "Log copied to clipboard".

---

## 3. macOS UI inventory

### 3.1 App shell & system surfaces

| Surface | File | Status | Notes |
|---|---|---|---|
| `WindowGroup(id: "main")` 590×590, hidden title bar, transparent, movable by background | `CrossivaApp.swift` | ACTIVE | The only app window. Content size fixed. |
| `ContentView` router | `ContentView.swift` | ACTIVE | `isPaired && isSetupComplete` → `NewHomeScreen`; else `LandingScreen`. |
| Activation policy | `AppDelegate.updateDockPolicy` | ACTIVE | Unpaired = Dock app; paired = accessory (no Dock). **Flips mid-onboarding** when `isPaired` becomes true. |
| `NSStatusItem` ("doc.on.clipboard" SF Symbol) | `AppDelegate.updateMenuBarState` | CONDITIONAL | **Exists only while paired.** |
| `NSPopover` 280×400 → `MenuBarView` | `CrossivaApp.swift`, `MenuBarView.swift` | ACTIVE (paired) | See 3.3. |
| `OTPBubbleWindow` / `OTPNotificationBubble` (borderless, `.popUpMenu` level, 220×140) | `OTPNotificationBubble.swift` | CONDITIONAL (hybrid listener) | "OTP Copied Successfully", masked code revealed on hover, auto-dismiss 4.5 s. **Status-item click re-shows the bubble instead of the menu** while an OTP is recent. |
| `UpdateWindow` (NSWindow 400×450) | `UpdateWindow.swift` | ACTIVE | States: checking, available, downloading, verified ready, handed off, failed, up to date. Manual check shows "Crossiva update repository is not configured." |
| `MacDiagnosticConsole` (sheet, 500×400) | `MacDiagnosticConsole.swift` | ACTIVE | Mostly real checks (BLE, Wi-Fi, TCP), paced by nested `asyncAfter` for theatre. Then waits for Android pings. |
| Share extension (`ShareViewController`) | `CrossivaShare/SharedViewController.swift` | ACTIVE (no UI) | Files only. Silent. Opens the popover once the main app processes the files. |
| UNUserNotifications | `AppDelegate` | ACTIVE | Update + "file received → reveal in Finder". Permission requested **at first launch, before any explanation**. |
| Bluetooth TCC prompt | `WakeupReceiver.shared.start()` in `init` | ACTIVE | Fires at first launch, before onboarding explains why. |

### 3.2 Onboarding & main window screens

| Screen | File | Status | Notes |
|---|---|---|---|
| `SplashScreen` (4 s) + `LandingScreenAnimatedContent` | `SplashScreen.swift` | CONDITIONAL (unpaired launch) / **DUPLICATE** | A full second copy of the landing UI sits inside the splash. Its Get Started jumps straight to `QRGenScreen`, **skipping mode + BLE presence**. "Learn More"/"About" are no-ops. |
| `LandingScreen` | `LandingScreen.swift` | CONDITIONAL | "Crossiva / ReImagined the Apple Way", Get Started. "Learn More"/"About" **no-op**. |
| `SyncMode` + confirm `.alert` | `SyncMode.swift` | CONDITIONAL | Hybrid / Local cards. Writes `sync_mode`. |
| `BLEDiscover` + "Mac already paired" alert | `BLEDiscover.swift` | CONDITIONAL | "Mac is Discoverable", "Broadcasting as {name}", CANCEL. Presence → QR. |
| `QRGenScreen` + `CountryPickerView` popover + enlarged-QR overlay | `QRGen.swift` | CONDITIONAL; also from Home re-pair | "One Scan. Infinite Sync.", 3 numbered steps, country button ("Detecting location…", falls back to **France**), "Connected to 🇨🇦 Canada server" pill (shown before anything is connected), cloud error notice, "Waiting for phone to scan…". Region change **restarts the app**. |
| `WiFiConnect` (local mode) | `wificonnect.swift` | CONDITIONAL | "Setting up fast local sync": TCP server listening / Port N / Android connected from {ip} / Secure Handshake. |
| `ConnectedScreen` | `ConnectedScreen.swift` | CONDITIONAL | "You're Connected / Your Phone is now linked with **{Mac name}**" (wrong subject). |
| `FinalScreen` | `Final.swift` | CONDITIONAL | "Almost there. Just Need a few permissions": File Storage Location (Choose…), Notifications toggle, Share Extension toggle + Settings alert, Finish Setup. Comments mention Accessibility, but it isn't shown. **Only place to set the storage location.** |
| `NewHomeScreen` (590×590 dashboard) | `NewHomeScreen.swift` | ACTIVE | Home tab: Transfer card (Speed / Status / **Health: 100%**), Device card (name, battery chip), Sync card (Sync from Android, Sync to Android, Sync OTPs), quick actions **RePair (no confirm)** / Send File / **Repair** (→ diagnostics), Clipboard History card with **Reset Pairing** (confirm) and **Clear History** (no confirm). History tab: search, filters, list. `NHSNavPill`, file drop target. Duplicates the popover. |
| `NHSHistoryTab` | `history.swift` | ACTIVE | Search, filters (All/Text/OTP/Links/Screenshots/Files), masked OTP until hover, **Retry no-op** (`history.swift:302`). History is **in-memory only** (lost on restart). |

### 3.3 Menu bar popover (`MenuBarView`)

| Element | Status | Notes |
|---|---|---|
| Header: status dot + device name / "Not Connected" + subtitle | ACTIVE | Green when paired regardless of reachability. "Connected • Ready" is never verified. |
| LAST SYNCED (2 items) / "Nothing synced yet" | ACTIVE | |
| Transfer row with progress + cancel + `ShimmeringEncryptionBadge` "End to End Encrypted" | CONDITIONAL | Shimmer animation on a security claim. |
| "Sync Active / Sync Paused" toggle | ACTIVE | A second pause concept, separate from the direction toggles. |
| "Ultra Fast Transfer" toggle + alert | ACTIVE | Mac only, `@AppStorage`. Pushed to Android over BLE; Android has no UI for it. |
| "Send File to {first two words of name}" | CONDITIONAL | |
| "Check for Updates" | ACTIVE | |
| Dashboard / **Re-pair** (Touch ID → clear pairing → inline QR) / Quit | ACTIVE | **Re-pair clears pairing → `isPaired=false` → the status item hosting this popover is removed**, so the inline QR view probably never stays visible (*verify on device*). |
| Inline `rePairQRView` "Scan to connect" | CONDITIONAL | See above. |

### 3.4 Dead / component-only Mac UI

| File | Status |
|---|---|
| `HomeScreen.swift` (`HomeScreen`, `CheckEncryptionCard`, `RePairButton`, Tick/Loading/Lock Lottie views), 678 lines | LEGACY / DEAD |
| `InnerGlassCard.swift` | DEAD |
| `ClipboardHistoryRow.swift` | COMPONENT (used by `NewHomeScreen`) |
| `MeshBackground.swift` | COMPONENT (used by 11 screens) |
| Preview data "Bhanu's Pixel 8", "github.com/bunty/crossiva" | Inherited preview content |

---

## 4. Current navigation map

### Android

```
Launcher
  └─ MainActivity ── isPaired? ──┬─ no ─► landing ─► syncmode ─┬─(Local, first run)─► Toast + PROCESS KILLED ─► (relaunch) landing …
                                 │                              └─(Hybrid / Local 2nd time)─► bluetooth ─(perms)─► pairing
                                 │                                                                                      │ BLE Connected
                                 │                                                                                      ▼
                                 │                                                     qrscan?startCamera=true ──(invalid)─► qrscan (camera off)
                                 │                                                        │  (mode mismatch dialog?)
                                 │                                                        ▼
                                 │                                                     localnetwork ──Success──► connection ──► permission ──(all 6)──► homescreen
                                 │                                                        └─ Failed: no exit (back = leave app)
                                 └─ yes ─► homescreen  (permissions never re-checked)
homescreen ─┬─ [Home tab] ─┬─ Re-pair pill ─┐
            │              └─ Repair action ┴─► diagnostics ─┬─ Cancel ─► back
            │                                                ├─ "Repair Permissions" ─► App info (system)
            │                                                └─ "Continue to Re-pair"/"Continue Anyway" ─► clearPairing (local only) ─► bluetooth (stack cleared)
            └─ [History tab]
ShareActivity (from any app) ─► Toast / FGS notification ─► finish
```

### macOS

```
Launch ─► (requests Notifications + Bluetooth immediately)
  ├─ unpaired: Dock app, window ─► Splash 4 s (contains duplicate Landing whose Get Started ─► QRGen directly)
  │      └─► Landing ─► SyncMode (alert) ─► BLEDiscover ─(phone presence)─► QRGen ─┬─(region differs)─► APP RESTARTS ─► Splash …
  │                                                                               ├─ hybrid: isPaired ─► ConnectedScreen ─► FinalScreen ─► NewHomeScreen
  │                                                                               └─ local: pairing_ack ─► WiFiConnect ─► ConnectedScreen ─► FinalScreen ─► NewHomeScreen
  │      (Dock icon disappears + status item appears the moment isPaired flips, mid-flow)
  └─ paired: accessory app + status item; main window shows NewHomeScreen
        NewHomeScreen ─┬─ RePair tile ─► clearPairing (no confirm) ─► QRGen
                       ├─ Repair tile ─► MacDiagnosticConsole sheet
                       ├─ Reset Pairing (confirm) ─► unpaired ─► Landing
                       └─ History tab
        Status item click ─┬─ recent OTP? ─► OTP bubble (menu NOT shown)
                           └─ else ─► Popover ─┬─ Dashboard ─► main window
                                               ├─ Re-pair ─► Touch ID ─► clearPairing ─► status item removed
                                               ├─ Check for Updates ─► UpdateWindow
                                               └─ Quit
Finder Share ─► extension (no UI) ─► Darwin notify ─► app sends files ─► popover opens
```

---

## 5. Current end-to-end user journeys

Format: **state** → *user action* → `system action` → **next state**. ⚠ marks a confusing transition.

**A. First launch**
- Android: **system splash** → `500 ms scale/fade` → **Landing** (animated mesh) → *Get Started* → `background pulse` → **Sync Mode**.
- Mac: **launch** → `Notification permission prompt + Bluetooth TCC prompt` ⚠ (no context yet) → **Splash 4 s** ⚠ (mandatory wait; an interactive duplicate landing is underneath) → **Landing** → *Get Started* → **Sync Mode**.

**B. Permissions setup**
- Android: Bluetooth runtime perms at **Find your Mac** → Camera at **QR scan** → after pairing, **Just Few Permissions** walks Accessibility → Notifications → Display over apps → Notification access → SMS → Battery optimisation, one at a time, polled each second → *Continue* only when all six are granted ⚠ (no skip; SMS/Accessibility forced even if the user only wants clipboard). Location, Nearby Wi-Fi and Photos are never explained.
- Mac: Notifications + Bluetooth at launch → Location (region detection on QR screen) ⚠ → **FinalScreen**: storage folder, Notifications, Share Extension → *Finish Setup*.

**C. Unpaired Android** — Always starts at **Landing**, including after a mid-onboarding kill. There's no way to resume at the step reached.

**D. Unpaired Mac** — Dock app, no menu bar icon ⚠ (a menu bar utility with no menu bar presence). Window shows Splash → Landing.

**E. Bluetooth discovery**
- Android **Finding your Mac…** → `BLE scan` → Mac cards appear in a horizontal carousel → *CONNECT* → `GATT presence write, 10 s timeout` → error text "Timeout — is the Mac nearby and awake?" ⚠ (no rescan/retry button).
- Mac **Mac is Discoverable / Broadcasting as {name}** → waits passively.

**F. Android selects Mac** → *CONNECT* → `BLEConnector.Connected` → **QR scanner** (camera auto-starts, Bluetooth screens popped).

**G. Mac presents QR** → `presence received` → **QRGen** → `location lookup → region → maybe restart app` ⚠ → QR + 3 instructions + "Connected to 🇨🇦 Canada server" ⚠ (no connection exists yet) + "Waiting for phone to scan…".

**H. Android scans QR** → `parse` →
- invalid → Toast "Invalid QR Code" → scanner reloads **with camera off** ⚠
- mode differs → **"Sync Mode Mismatch"** dialog ⚠ (user chose a mode on each device independently)
- local → `save pairing + BLE scan-ack` (Toast if ack fails, continues anyway ⚠) → **Local network setup**
- hybrid → `Firestore createPairing` → failure: Toast "Pairing failed: {raw exception}" ⚠ → back.

**I. Pairing handshake**
- Android **Setting up fast local sync…**: Wi-Fi → "Finding Mac on network…" → "Establishing HTTPS route…" ⚠ (inaccurate: it's an authenticated TCP route) → `Success` → **Connected**. On `Failed`: step stays pending, reason shown, **no button** ⚠⚠.
- Mac hybrid: `isPaired` → **You're Connected**. Mac local: `pairing_ack` → **WiFiConnect** (TCP listening / Android connected / Secure Handshake) → **You're Connected**.

**J. Pairing success**
- Android typewriter "You're Connected" + Lottie → *Continue* → **Permissions** → **Home**.
- Mac "You're Connected / Your Phone is now linked with {Mac name}" ⚠ → **FinalScreen** → *Finish Setup* → **Dashboard**. Dock icon vanished at the moment of pairing ⚠.

**K. Returning paired user**
- Android → **Home** directly. Shows "Connected to {Mac}" whether or not anything is reachable ⚠. Permissions are not re-validated.
- Mac → accessory + status item + main window with dashboard (*verify on device*: WindowGroup restores/opens at launch).

**L. Clipboard sync**
- Android → Mac: *copy* → `Accessibility detects → ghost activity reads → BLE/TCP send` → history "Sent to Mac". No visible confirmation besides a brief "SYNCING".
- Mac → Android: *copy on Mac* → `push` → `ghost activity sets clipboard` → notification "Clipboard Synced" each time.

**M. OTP sync** → SMS/notification → `extract + send` → Android notification "OTP Detected {code}" → Mac copies + bubble "OTP Copied Successfully" (masked, hover to reveal, 4.5 s). While "recent", clicking the menu bar icon re-shows the bubble instead of the menu ⚠. The Mac OTP *listener* only starts in hybrid mode (`AppDelegate` sink). Confirm the local-only OTP path on device.

**N. Image transfer** → "Captures" toggle (Android) → copied image → history "Image Sent" / "[Image]". The History filter is called "Screenshots" and never matches stored type "Image" ⚠.

**O. File transfer**
- Android: *Send File* (single file picker) → Toast "Sending file to Mac..." → `send` → notification. History shows "File Sent" without the file name ⚠.
- Mac: drag onto window / Send File (popover or dashboard) / share extension → popover progress + cancel → Android notification "Receiving from Mac {file} n%" + Cancel → "File received — saved to Downloads".

**P. Ultra-Fast** → Mac popover toggle → alert "Uses larger chunks…" → `BLE setting push`. Android has no indicator ⚠. If the phone is out of BLE range the setting can desync (*verify*).

**Q. Reconnect after restart**
- Android: `MacPushForegroundService` started on resume. UI unchanged ("Connected to").
- Mac: `restorePairing` → hybrid validates Firestore doc → valid: listen; invalid: `unpair()` + `repairNotice` → see S.

**R. Device unavailable**
- Android: Home still says "Connected to … / READY" ⚠. A send fails → History "Failed" + "Transfer Failed" notification. A large send in hybrid → `PendingCloudApproval` → **no dialog outside onboarding; transfer silently stalls** ⚠⚠.
- Mac: popover "Connected • Ready" green ⚠.

**S. Pairing lost / stale**
- Mac: `unpair()` → Dock icon reappears, status item vanishes, window shows **Landing** ⚠. The `repairNotice` ("…updated for security. Please pair your phone again.") is only visible **three screens later** on QRGen ⚠⚠.
- Android: no UI detection. Stays on Home.

**T. Explicit unpair**
- Android: **no "Forget Mac" anywhere** ⚠⚠. The only path is Repair/Re-pair → Diagnostics → "Continue to Re-pair" → `DeviceManager.clearPairing` (local only; the cloud doc and the Mac remain paired) ⚠.
- Mac: three different paths: Reset Pairing (confirm), RePair tile (no confirm) ⚠, menu Re-pair (Touch ID; removes its own popover) ⚠.

**U. Local-only mode**
- Android: *Select Local Sync* → confirm sheet → `setSyncMode` returns "restart" on a fresh install (Firebase was initialised for the default "hybrid") → **Toast + `killProcess`** ⚠⚠ → user relaunches → Landing → must pick Local *again*.
- Mac: no restart. Local skips FCM/OTP listener.

**V. Hybrid/cloud** → Firestore pairing + FCM. Large-file cloud fallback asks "Send X MB via cloud (Firebase)?" (jargon) — and only on the onboarding screen.

**W. Region selection** → Mac only, on the QR screen (country picker or location auto-detect, fallback "France"). A change restarts the app. Android silently adopts the region from the QR. **No way to view or change the region after setup on either platform** ⚠.

**X. Permission revoked after setup**
- Android: no surface in live UI (the System Status section is in dead `Homescreen.kt`). Diagnostics may catch some.
- Mac: none.
Features just stop working ⚠⚠.

**Y. Update available**
- Android: auto-check on Home load (URL blank → never). Push → notification with trusted-domain check → dialog → download → install. Manual check → "App is up to date!" (false while unconfigured) ⚠.
- Mac: auto-check 3 s after launch. Manual → `UpdateWindow`.

**Z. Update failure**
- Android: Toast with the failure message, then state reset.
- Mac: `UpdateWindow` "Update Failed" + message (for example "Crossiva update repository is not configured.").

**AA. Diagnostics**
- Android: Re-pair / Repair → full-screen console auto-runs checks (BLE perm, adapter, location, Wi-Fi, BLE ping, TCP ping, network match, VPN, battery) → CTA "Repair Permissions" / "Continue Anyway" / "Continue to Re-pair" → **clears pairing** ⚠⚠.
- Mac: Repair tile → console sheet → "Waiting for active pings from Android… Open Crossiva on your Android and run Diagnostics", which tells the user to run the Android flow that wipes the pairing ⚠.

**AB. Share from Android** → share sheet → Crossiva → text: Toast "Sharing text to Mac…", files: FGS notification → finish. Unpaired → no check; fails later ⚠.

**AC. Share extension (Mac)** → Finder Share → Crossiva → no UI → bookmarks queued → main app sends → popover opens. If unpaired there's no status item to host the popover. If the app isn't running, files wait silently until next launch ⚠.

---

## 6. Duplicate / dead / legacy screens

| Concept | Copies today | Verdict |
|---|---|---|
| Android "home" | `Homescreen.kt` (dead), `DashboardScreen.kt` (dead), `NewHomeScreen` (live) | Delete both dead ones after salvaging requirements (reset-with-confirm, system status, trusted domains, version). Rebuild Home. |
| Android status card | `ConnectionRouteCard.kt` (dead, public) + private `ConnectionRouteCard` in `newhomescreen.kt` | One honest Status component. |
| Android quick actions | `QuickActionsGrid.kt` (dead) + `QuickActionsCard` | Replace with a single "Send" entry point. |
| Android recent activity | `RecentActivityList.kt` (dead) + `RecentSyncsCard` (dead) + `HistoryScreen` | One `ActivityRow` component, used in Home preview and Activity. |
| Android nav bar | `CrossivaNavBar.kt` (dead) + `LiquidGlassNavBar` | Remove both (see IA). |
| Android permissions | `Permission.kt` (dead) + `Permissionpage.kt` | Replace with just-in-time capability setup. |
| Android landing | `LandingScreen` + `LandingPage2` (dead route) | Single Welcome. |
| Android diagnostics | `DiagnosticConsoleScreen` used as the re-pair gateway | Split: Troubleshoot (read-only) vs Forget device (explicit). |
| Mac landing | `SplashScreen` + `LandingScreenAnimatedContent` + `LandingScreen` | One Welcome step inside the onboarding window. No splash. |
| Mac home | `HomeScreen.swift` (dead) + `NewHomeScreen.swift` + `MenuBarView` | Delete both dashboards. The popover is home. |
| Mac re-pair | RePair tile, Reset Pairing, menu Re-pair, `RePairButton` (dead), `NHSRePairButton` | One "Forget this phone…" in Settings, plus "Pair again" in the needs-repair state. |
| Mac pairing screens | `BLEDiscover` → `QRGen` → `WiFiConnect` → `ConnectedScreen` | One "Pair" step with internal sub-states. |
| Cards | `InnerGlassCard` (dead), `GlassCard`, `NHS*Card` ×7 | One `Panel`/`Group` primitive per platform. |
| Diagnostics | Android console + Mac console + diagnostic pings | Shared Troubleshoot model; human-language results; console log behind "Details". |

---

## 7. UX problems ranked

### Critical (breaks trust, loses data/pairing, or blocks the user)

| # | Problem | Evidence |
|---|---|---|
| C1 | Choosing Local on Android kills the app; the user must choose again after relaunch | `MainActivity.kt:47-51, 283-293`; `FcmTokenPolicy.requiresLocalRestart` |
| C2 | Android local-network setup has no failure exit (no retry/skip/back), so hybrid users on a different network can't finish onboarding | `LocalNetwork.kt:56-98, 160-190` |
| C3 | Pairing destroyed without confirmation: Mac RePair tile; Android Diagnostics green "Continue to Re-pair" when nothing is wrong | `NewHomeScreen.swift:74-80`; `DiagnosticConsoleScreen.kt:168-190` |
| C4 | Android re-pair clears only local state; the cloud pairing and the Mac stay "paired" | `MainActivity.kt:546` uses `DeviceManager.clearPairing`, not `FirestoreManager.clearPairing` |
| C5 | Status is fake: "Connected to", READY, full bar, Health 100%, "Wi-Fi" (Android); "Connected • Ready" green, Health 100%, "Connected to Canada server" (Mac) | `newhomescreen.kt:380-762`; `MenuBarView.swift:441-460`; `NewHomeScreen.swift:291`; `QRGen.swift:255-263` |
| C6 | Cloud-fallback approval has no UI after onboarding, so large transfers stall silently | `LocalSyncManager.kt:558`; dialog only in `LocalNetwork.kt` |
| C7 | Android cannot be used until all six special permissions (incl. SMS, Accessibility, overlay) are granted | `Permissionpage.kt` |
| C8 | Mac silently restarts itself during onboarding on region change, losing progress | `QRGen.swift:509-545` |
| C9 | Stale pairing on Mac is surfaced only three screens deep; Android has no detection | `PairingManager.swift:296-302, 351-353`; `QRGen.swift:277` |
| C10 | No "Forget device" on Android; the Mac re-pair removes the status item hosting its own UI | §5 T |

### High

| # | Problem |
|---|---|
| H1 | Silent permission/hardware failures: BLE denial does nothing; camera denial is blank; scan failure has no rescan; share while unpaired gives no feedback. |
| H2 | No Settings on Android. Mac settings are scattered (popover, dashboard, onboarding-only storage folder). Sync mode and region can't be viewed or changed. Trusted-domains UI is unreachable. |
| H3 | Mac isn't a real menu bar utility: no status item while unpaired, the Dock icon toggles mid-flow, a 590×590 dashboard duplicates the popover, no launch-at-login, no Settings window (⌘,). |
| H4 | Mac status-item click is hijacked by the OTP bubble. |
| H5 | Mac 4 s splash on every unpaired launch, with an interactive duplicate landing that bypasses mode + BLE gating. |
| H6 | Permission prompts with no context: Mac Notifications + Bluetooth at first launch; Location for region on the QR screen. |
| H7 | Update UX is misleading: "App is up to date!" while the update source is unconfigured; the Android update dialog lost the untrusted-domain warning that the dead screen had. |
| H8 | History: Retry is a no-op (both platforms); filters never match stored types; Mac history is lost on restart; Android stores clipboard text (possibly OTPs and links) in plain SharedPreferences, with no Clear option on Android. |
| H9 | Rigid layouts: 5 Android onboarding screens absolutely positioned from a 412×915 frame; all Mac screens fixed 590×590. They break with large fonts, landscape, tablets, localisation and window resizing. |
| H10 | Dead buttons: Hotspot ("coming soon"), Learn More, About, Buy Me a Coffee (no URL). |
| H11 | Sync mode chosen independently on both devices → "Sync Mode Mismatch" dialog. |
| H12 | Raw exception text in toasts ("Pairing failed: {e.message}"). |

### Medium

| # | Problem |
|---|---|
| M1 | Terminology chaos: *Re-pair / RePair / Repair / Reset Pairing / Unpair*; *Sync to Mac* vs *Sync to Android* both controlling one direction from opposite sides; *Captures* vs *Screenshots* vs *Image*; *OTP* vs *code*; *Hybrid*; *Ultra Fast*. |
| M2 | Jargon on primary screens: Bonjour, BLE, GATT, TCP server listening, Port N, "HTTPS route" (wrong), Firebase, "Secure Handshake", raw IPs ("From 192.168…", "Mac found at …"). |
| M3 | Wrong/odd copy: "Your Phone is now linked with {Mac name}", "Just Few Permissions", "ReImagined the Apple Way", "Display Over Apps: Detect copy events", "sync is instantly". |
| M4 | Toasts used for success claims before completion ("Sent to Mac via Local Network!"). |
| M5 | Persistent notification "Crossiva is listening". |
| M6 | Ultra-Fast is a Mac-only technical toggle with no Android mirror. |
| M7 | Two pause concepts on Mac ("Sync Active" toggle vs direction toggles). Direction toggles exist on both devices for the same flow. |
| M8 | Android forces a dark Material scheme over a light gradient, with no real dark mode. Mac ignores system appearance. |
| M9 | Clipboard Synced notification on every receive (noise). |
| M10 | Share extension is files-only, silent, and has no target confirmation. |
| M11 | OTP bubble is hover-to-reveal only (keyboard/VoiceOver inaccessible). Android OTP notification shows the full code. |
| M12 | Mac diagnostics directs the user to run Android diagnostics, whose CTA wipes the pairing. |

### Cosmetic

- 48sp blurred-shadow page titles; heavy text shadows everywhere.
- Inconsistent corner radii (10/12/14/16/18/20/24/32) and spacing (6–28 px with no scale).
- Mixed type: bundled Roboto plus custom-named "SF Pro"/"SF Pro Display" fonts.
- Per-tab staggered slide-ins (400–700 ms) on every tab switch; typewriter headline; shimmering security badge; animated mesh gradient; bouncy update dialog.
- Lottie icons for nav tabs; mixed icon sources (SF Symbols, Material, inherited SVGs, PNG).
- Buy-Me-a-Coffee PNG in the primary toolbar.

### Accessibility (cross-cutting)

- `Modifier.clickable(indication = null)` boxes with no `Role.Button`, no ripple and no focus state.
- `contentDescription = null` on meaningful icons.
- 9–11sp captions; white-on-periwinkle contrast likely below WCAG AA.
- Hover-only reveals on Mac.
- No reduced-motion handling (mesh, typewriter, shimmer, spring scale).
- Fixed frames ignore Dynamic Type equivalents.

---

## 8. Proposed Crossiva information architecture

**Principle:** Crossiva is *one relationship* (this phone ↔ that Mac) plus *a stream of things that moved between them*. Everything else is settings.

```
CROSSIVA
├── Connection    (is my Mac/phone there? is it working? — one sentence + one indicator)
├── Activity      (what moved, which way, did it work, retry/open/copy)
├── Send          (push something now — clipboard, file, photo)
└── Settings
    ├── What syncs     (Clipboard, Images, Codes, Files — per-direction)
    ├── Device         (name, verified since, connection route, Forget…)
    ├── Privacy & security (how it works, local vs away, history retention, trusted sources)
    ├── Notifications
    ├── Troubleshoot   (guided checks, report)
    ├── Advanced       (Away sync & region, high-speed transfers, logs)
    └── About          (version, updates, licenses incl. Crossiva MIT notice)
```

### Android: a single hub, no bottom bar

There are only two meaningful destinations (Home and Activity). A two-item bottom bar wastes 80dp and the floating "liquid glass" pill is a Crossiva signature. Proposed:

- **Home** (root): Connection header → "Now" transfer slot → Send row → recent activity (5) → "All activity".
- **Activity** (push): full timeline, filters, search.
- **Settings** (top-app-bar icon → push).
- **Device** (tap the connection header → push).
- Sheets: Send, Activity item, Update, Forget device confirm.

*Reconsider a nav bar only if v1.x adds multiple devices (then "Devices" earns a tab).*

### Mac: menu bar first

- **Menu bar extra** always present (paired or not). Icon communicates state.
- **Popover** = home: connection, now/transfer, recent activity, quick actions, footer (Settings…, Quit).
- **Windows only when needed:** Onboarding (first run / re-pair), Settings (standard `Settings` scene, ⌘,), Activity (optional larger history), Update.
- **No dashboard window.** No Dock icon after onboarding (LSUIElement behaviour), except while the onboarding or Settings window is frontmost if desired.

---

## 9. Proposed Android screen set (v1)

| # | Name | Purpose | Primary action | Secondary | Important states | Content hierarchy | Must NOT contain |
|---|---|---|---|---|---|---|---|
| A1 | **Welcome** | Explain Crossiva in one breath | Set up with your Mac | "Already set up on another phone?" help link | — | Mark → 1-line value ("Your phone and Mac, as one.") → 3 tiny proof points (Local-first · Encrypted · No account) → CTA | Mode choice, region, feature chips wall, tagline about Apple |
| A2 | **Find your Mac** | BLE discovery with in-context Nearby-devices permission | Tap the found Mac | "Don't see it?" sheet (open Crossiva on Mac, Bluetooth on, same room) | needs permission · permission denied (→ Settings) · Bluetooth off (→ enable) · scanning · found (list) · connecting · timeout (Try again) | Title → instruction → device list (Mac name + "Nearby") → help | Carousel cards, IPs, "GATT", REQUIRED chip |
| A3 | **Scan code** | Camera scan of the Mac's code | (auto-scan) | Torch; "Having trouble?" | camera permission rationale/denied · scanning · invalid code (inline, keep camera running) · verifying | Viewfinder → "Scan the code on {Mac name}" → help | Header card, Lottie, a separate "Scan QR" button |
| A4 | **Connecting** | Verify trust + establish route | (none; progress) | Cancel; "Continue without local connection" (hybrid only, after failure) | verifying · finding Mac on Wi-Fi · secured · failed (Try again / Troubleshoot / Use away sync) | Large device pair glyph → one status line → 3 quiet steps | "HTTPS", Bonjour, IPs, raw exceptions |
| A5 | **You're set** | Confirm + offer capabilities | Done | — | — | "Connected to {Mac name}" + verified indicator → capability list (optional) | Typewriter, permissions gate |
| A6 | **Capabilities setup** (sheet or step, each skippable) | Grant only what features need | Turn on (per row) | Not now | per-capability: off · needs permission · on · restricted | Rows: *Send copies automatically* (Accessibility), *Forward verification codes* (SMS / Notification access), *Stay connected in background* (Battery), *Notifications* | Overlay permission as a separate concept (fold into the clipboard row if still required), forced order |
| A7 | **Home** | At-a-glance health + send | Send (FAB-like or prominent button) | Device header → Device; Activity; Settings icon | connected (local) · connected (away) · looking · unavailable · paused · needs attention (issues list) · needs re-pair · transfer active | Connection header (device, one-line status, privacy chip) → Now slot (active transfer) → Issues (only if any) → Recent activity (5) → All activity | Toggle grid, speed/health stats, update/coffee buttons, Re-pair button |
| A8 | **Send sheet** | Push now | Send clipboard | Choose file(s), Choose photo | disabled when unavailable (explain why) | Target device header → 3 actions | "Send Test", Hotspot |
| A9 | **Activity** | Full history | Item tap | Filter (All, Text, Codes, Images, Files), search, Clear history | empty · loading · failed items with Retry · cloud approval pending | Day-grouped rows | Fake filters that never match |
| A10 | **Activity item sheet** | Act on one item | Copy / Open / Retry | Delete from history, share | sent · received · failed (reason) · cancelled · awaiting approval | Preview → meta (direction, device, time, route, size) → actions | Raw paths |
| A11 | **Device** | The relationship | — | Rename?, Forget this Mac… | connected/away/unavailable · verified since · route | Device identity → status → security summary → Forget | Diagnostics console |
| A12 | **Settings** | Preferences | — | Sections per IA | — | Grouped M3 list | Destructive actions without confirm |
| A13 | **Privacy & security** | Explain model | Learn more | History retention, trusted update sources | local · away | Plain-language explainer → details expander | Crypto primitives on top level |
| A14 | **Troubleshoot** | Guided checks | Run checks | Share report, Open system settings | running · all good · issues (each with Fix) | Checklist with human labels → Details (log) | "Continue to Re-pair" |
| A15 | **Re-pair needed** (full-screen Home state) | Recover | Pair again | Why did this happen? | stale/revoked · Mac forgot this phone | Explanation → CTA | Blame-y security wording |
| A16 | **Update sheet** | Update | Download & install | Later, Release notes | available · downloading · ready · failed · untrusted source warning | Version → notes → CTA | Emoji, "Crossiva blue" |
| A17 | **Share target sheet** | Share from other apps | Send to {Mac} | Cancel | unpaired (→ open Crossiva) · unavailable · sending (progress) · sent | Compact bottom sheet over host app | Toast-only feedback |

Total: **~12 screens + 5 sheets** (vs 11 routes + ~25 dead/duplicate UI units today).

---

## 10. Proposed macOS screen set (v1)

| # | Name | Purpose | Primary action | Secondary | Important states | Content hierarchy | Must NOT contain |
|---|---|---|---|---|---|---|---|
| M1 | **Menu bar extra** (icon) | Ambient status | Click → popover | Drop files onto icon to send | idle-connected · away (cloud) · unavailable (dimmed) · transferring (progress ring) · attention (badge dot) · unpaired (outline) · paused | Monochrome template glyph + state modifier | Colour icons, clipboard metaphor |
| M2 | **Popover** (~340×auto, max ~520) | Home | Context: Send File… / Pair… / Resolve | Pause syncing, Settings…, Quit | unpaired · connected · away · unavailable · transferring · needs attention · needs re-pair · paused | Header (phone name, status line, privacy chip) → Now (transfer) → Recent (5 rows, hover actions) → Actions → Footer | Ultra-Fast toggle, Check for Updates button, Dashboard, Re-pair, shimmer badge |
| M3 | **Onboarding window** (single window, ~520×600, stepper) | First-run + re-pair | Step CTA | Help | welcome · waiting for phone (Bluetooth explained in context) · show code (after BLE presence, same window) · verifying · connected · finishing touches | One focal element per step, consistent bottom bar | Splash, Learn More/About, country picker, region server pill, separate WiFiConnect/Connected screens |
| M4 | **Finishing touches** (last onboarding step) | Optional setup | Done | Open at login ✓ (default on), Notifications, Share extension, Save files to… | each toggle state | Checklist | Mandatory gates |
| M5 | **Settings window** (`Settings` scene, tabs) | All preferences | — | — | — | **General** (open at login, notifications, updates) · **Sync** (Clipboard, Images, Codes, Files per direction; save location) · **Device** (phone, status, verified since, Forget…) · **Privacy** (local/away, history retention, trusted sources) · **Advanced** (region, high-speed transfers, Troubleshoot, logs) · **About** (version, licenses) | Dashboard visuals |
| M6 | **Activity window** (optional, resizable) | Search full history | — | Filter, Clear history | empty · failed with Retry | Standard list/table | Fixed 590 frame |
| M7 | **Code toast** (OTP HUD near menu bar) | "Code copied" | (auto) | Click to show; Copy again | appear · hover · expire | "Code from {phone} copied" + masked code + ⌘V hint | Being the response to a status-item click |
| M8 | **Incoming file / transfer notifications** | System notifications | Show in Finder | — | received · failed (Retry) | — | Marketing |
| M9 | **Update window/sheet** | Update | Download & Verify | Release notes, Later | as today, tidied | Version → notes → CTA | Emoji |
| M10 | **Troubleshoot sheet** (from Settings ▸ Advanced or attention state) | Guided checks | Run again | Copy report | running · good · issues | Checklist → details | Fake typing delays, instructions to run Android flows that wipe pairing |
| M11 | **Forget phone confirm** (alert) | Explicit unpair | Forget | Cancel | — | Consequence sentence | Touch ID theatre without explanation |
| M12 | **Share extension sheet** (compact) | Confirm target | Send to {phone} | Cancel | unpaired · unavailable · ready | Target + file count | Silent failure |

---

## 11. Unified component system

Shared *concepts* with platform-native *implementations* (Compose M3 / SwiftUI + AppKit).

| Component | Purpose | Android impl | Mac impl | States |
|---|---|---|---|---|
| **DeviceIdentity** | Show the other device | Header row: glyph + name + status line | Popover header | connected-local · connected-away · looking · unavailable · paused · needs-repair |
| **StatusLine** | One human sentence | `Text` + leading `StatusDot` | same | (from state model) |
| **StatusDot / Glyph** | Colour + shape (never colour alone) | 8dp dot + icon variant | template image variant | ok · away · busy · warning · error · inactive |
| **PrivacyChip** | "Local · Encrypted" / "Away · Encrypted" | Assist chip → Privacy sheet | Small label → Privacy pane | local · away · unverified |
| **TransferRow** | Any item moving | ListItem + `LinearProgressIndicator` | Row + `ProgressView` | queued · preparing · sending · receiving · awaiting approval · done · failed · cancelled |
| **ActivityRow** | History item | ListItem w/ type icon + direction arrow | NSTableView/List row | sent · received · failed |
| **IssueCard** | Something needs the user | Card with Fix button | Popover callout | permission · bluetooth · wifi · battery · storage · update · re-pair |
| **ActionRow / SendAction** | Primary verbs | Buttons / sheet items | Menu-like rows with shortcuts | enabled · disabled-with-reason |
| **SettingRow** | Toggle / nav / value | M3 `ListItem` + `Switch` | `Form` rows | — |
| **StepScaffold** | Onboarding step | Scaffold w/ bottom CTA bar | Window content w/ bottom bar | — |
| **PermissionPrimer** | Explain before system prompt | Sheet | Inline step | not asked · granted · denied (→ settings) |
| **CodeToast** | OTP | Notification (Android) | HUD panel | shown · revealed · expired |
| **EmptyState** | Nothing yet | Illustration-light text + action | same | — |
| **ConfirmDestructive** | Forget/clear | M3 AlertDialog | NSAlert / `.confirmationDialog` | — |

---

## 12. State model recommendation

### 12.1 Current state sources (where contradictions come from)

**Android**
- `DeviceManager` prefs: `isPaired` (pairing id exists), `sync_mode` (defaults to `"hybrid"` *before the user chooses*, so "not chosen" can't be distinguished), target region, Mac IP, direction toggles, OTP/screenshot toggles, ultra-fast.
- `LocalSyncManager.state` (single global `SyncState`: Idle, CheckingWifi, DiscoveringMac, Found, SendingWakeup, Connecting, Streaming, Success, PendingCloudApproval, Failed). It's shared between onboarding and runtime.
- `AndroidTcpReceiver.isReceiving/receiveProgress/speed`.
- `BLEScanner.state`, `BLEConnector.state`.
- `AppUpdateInstaller.downloadState`, `UpdateNotificationManager` pending update, "ready APK" flag.
- Polled permission booleans (`PermissionHelper`) only inside the permission screen.
- Compose-local: `activeNetworkName` (polled every 2 s from IP prefix heuristics).

**Mac**
- `PairingManager`: `isPaired`, `isSetupComplete`, `pairingId`, `pairedDeviceName`, `pairingError`, `repairNotice`.
- `CrossivaServer`: `isListening`, `hasActiveClient`, `transferProgress`, `isSendingFile`, `sendFileProgress`, speed, file name, `lastError`.
- `WakeupReceiver`: `isReady`, `lastPing` (ip, battery, payloadType).
- `ClipboardManager`: `isSyncPaused`, `history` (memory), `lastSyncedTime`.
- `UserDefaults`: `sync_mode`, `server_region`, `selected_country_name`, `syncToMac`, `syncFromMac`, `UltraFastTransfer`, `is_setup_complete`.
- `MacUpdateManager`: 7 booleans/optionals. `OTPNotificationManager`: `lastOTPCode`, `showOTPIndicator`, `hasRecentOTP`.
- `QRCodeGenerator.cloudAuthError`.

### 12.2 Contradictions found

| # | Contradiction | Effect |
|---|---|---|
| 1 | Android `isPaired == true` while nothing is reachable | "Connected to {Mac}" + READY |
| 2 | Android `SyncState.Failed`/`PendingCloudApproval` while Home shows `isStreaming == false` | "READY" + full bar during a failed/stalled send |
| 3 | Android `Streaming` (sending) and `isReceiving` simultaneously | Card picks "SENDING" and hides the receive |
| 4 | Android `SyncState` reused for onboarding and runtime | Onboarding screen reacts to runtime sends and vice versa; `Success` persists |
| 5 | Android `isPaired` true + permissions incomplete (app killed on permission screen) | Next launch skips straight to Home with features broken |
| 6 | `sync_mode` default "hybrid" + Firebase initialised before choice | Choosing Local requires a process kill |
| 7 | Mac `isPaired && !isSetupComplete` | Landing shown while app is accessory (no Dock) and status item exists; BLEDiscover then says "Mac already paired" |
| 8 | Mac `isPaired` drives Dock policy + status item | UI chrome changes mid-onboarding; re-pair removes its own popover |
| 9 | Mac `hasRecentOTP` overrides status-item click | Menu unreachable for the OTP window |
| 10 | Mac `isSyncPaused` vs `syncToMac/syncFromMac` vs Android's own direction toggles | 3 overlapping "is sync on?" sources across 2 devices; may disagree |
| 11 | `UltraFastTransfer` stored on Mac, pushed to Android over BLE | Desync if push missed |
| 12 | `server_region` vs `FirebaseManager.configuredRegion` | Restart required; UI claims "Connected to … server" from preference alone |
| 13 | Mac `transferProgress in (0,1)` heuristic = "receiving" | Stale progress reads as an active receive |
| 14 | `repairNotice` in memory, rendered only on QRGen | Lost on restart; invisible on Landing |

### 12.3 Recommended product-level model (shared semantics, per-platform implementation)

```text
CrossivaState
├── setup: SetupState
│     notStarted | inProgress(step) | complete
├── pairing: PairingState
│     unpaired
│     paired(device: PeerDevice, verifiedAt, mode: Local|Away(region))
│     needsRepair(reason: revokedByPeer | securityUpgrade | identityLost | unknown)
├── link: LinkState                        // only meaningful when paired
│     connected(route: nearbyWiFi | bluetooth | away)
│     looking                               // actively trying
│     unavailable(reason: peerOffline | differentNetwork | bluetoothOff | wifiOff | noInternet)
│     paused(by: user)
├── issues: [Issue]                        // ordered by severity, each fixable
│     permissionMissing(capability) | storageLocationMissing | batteryRestricted
│     notificationsOff | updateAvailable(version) | updateFailed
├── transfers: [Transfer]                  // queue, not a single global state
│     Transfer { id, kind: text|code|image|file, direction, peer, size,
│                phase: queued|preparing|sending(p,speed)|receiving(p,speed)
│                       |awaitingApproval(route: away, size)|done|failed(reason, retryable)|cancelled }
└── capabilities: [Capability: enabled|needsPermission|off]   // clipboardOut, clipboardIn, codes, images, files, background
```

**Headline status derivation (single source for every status UI):**

```
needsRepair            → "Pair again to keep syncing"            (error)
paused                 → "Paused"                                 (inactive)
transfer active        → "Sending photo.jpg to MacBook… 42%"      (busy)
blocking issue         → "{Issue sentence}"                       (warning)
unavailable(reason)    → "MacBook isn't reachable — {reason}"     (inactive)
looking                → "Looking for MacBook…"                   (busy, subtle)
connected(nearby)      → "Connected nearby"                       (ok)
connected(away)        → "Connected through Crossiva Relay"       (ok-away)
```

Rules:
1. **"Connected" may only be shown from a fresh liveness signal** (recent ping/ACK or open TCP/BLE session, TTL ≈ 30–60 s), never from `isPaired`.
2. Onboarding gets its **own** state machine. It never reads runtime `SyncState`.
3. Persist `setup.complete` *per platform*, written only after the user leaves the final step. Re-validate capabilities on every foreground.
4. Store sync mode as `unset | local | away`. The Mac is the source of truth and is carried in the QR, so there's no mismatch dialog.
5. Direction toggles live in one place per direction (the *sending* side owns "send my copies"; the *receiving* side owns "accept copies"). Sync them both ways, or show the peer's setting read-only.
6. The OTP HUD never hijacks the status item.

*Not implemented. Recommendation only.*

---

## 13. Three premium visual directions

All three drop Crossiva's periwinkle mesh gradient, frosted-white glass cards, blue `#0A84FF` accent, Lottie icons and the 48sp shadowed titles.

### Direction 1: "Instrument" (precise, engineered calm)

- **Concept:** a well-made measuring instrument. Quiet surfaces; information is precise and earned. Status reads like a gauge, not a dashboard.
- **Mood:** confident, technical without jargon, Teenage-Engineering-meets-Things-3 restraint.
- **Typography:** neutral grotesk (Android: *Inter* or *Geist* via bundled variable font; Mac: SF Pro system). Tabular numerals for sizes and speeds. One weight step for hierarchy (Regular/Semibold). Small caps for labels.
- **Surfaces:** flat panels separated by hairlines (0.5–1px) rather than shadows. 12/8 radii. No blur.
- **Background:** warm off-white `#F6F5F2` / graphite `#151617` in dark. No gradients.
- **Accent:** a single "signal" colour, deep teal-green (`#0F7B6C` light / `#3CC7B0` dark), used *only* for live/connected state and primary CTA. Amber for attention, a muted red for errors.
- **Icons:** 1.5px stroke line icons with squared terminals. A custom two-node "link" mark for connection.
- **Animation:** short (120–200 ms), ease-out, no bounce. Progress as a thin determinate line. A connection pulse once on state change, never looping.
- **macOS:** native vibrancy only in the popover chrome (system material). Content is plain. SF Symbols for actions. Custom template glyph for the menu bar (two offset dots joined).
- **Android:** M3 with a custom tonal palette from graphite + teal. Flat `Surface`s with outline variant borders. Large-top-app-bar collapse on Home.

### Direction 2: "Mineral" (soft, tactile, consumer-warm)

- **Concept:** objects on a stone desk. Gentle depth, rounded forms, warmth. Feels like a premium consumer accessory (Nothing / Bang & Olufsen app territory, but softer).
- **Mood:** calm, friendly, trustworthy, home rather than lab.
- **Typography:** humanist sans (Android: *Plus Jakarta Sans* or *Figtree*; Mac: SF Pro Rounded for headings, SF Pro Text for body). Generous line height.
- **Surfaces:** solid, slightly raised cards with a single soft shadow (y=1, blur 3, 6% black). 16/12 radii. No translucency.
- **Background:** sand `#EFEBE4` / basalt `#1C1B19`. A very subtle noise texture is allowed on onboarding only.
- **Accent:** clay/terracotta `#C2643E` for primary, sage `#5E8C6A` for connected. Never both on one control.
- **Icons:** rounded 2px stroke, soft corners. Device glyphs are friendly silhouettes (phone, laptop) rather than abstract.
- **Animation:** springy but damped (response 0.35, damping 0.85). The "link" forms with a gentle stretch when connecting. Haptics on Android at connect/complete.
- **macOS:** popover with solid sand surface (opaque) inside system chrome. The onboarding window has a large friendly device illustration pair.
- **Android:** M3 Expressive shapes used sparingly (FAB, connection header). Dynamic colour **off** to preserve brand warmth (offer it as an option).

### Direction 3: "Ink" (editorial, typographic, brand-forward)

- **Concept:** a beautifully set page. Type does the work; colour is reserved. Strongest SinghEverything brand voice.
- **Mood:** premium, considered, quietly luxurious; reads like a high-end utility (Linear/Arc/iA Writer lineage without copying).
- **Typography:** pairing of a refined serif for big moments (Android/Mac onboarding headings: *Newsreader* or *Instrument Serif*) with a crisp sans for UI (Inter / SF). Headlines large but **no shadows**.
- **Surfaces:** almost no containers. Content sits on the page, grouped by whitespace and rules. Lists are full-bleed with dividers.
- **Background:** paper `#FBFAF7` / ink `#0E0F12`.
- **Accent:** ink-blue `#2B4BD9` (not neon, not purple) used for links/primary only. Status uses shape plus muted tone.
- **Icons:** minimal, thin (1.25px), geometric. A distinctive wordmark-led identity; the app icon is a typographic monogram "C" with a crossing stroke.
- **Animation:** cross-fades and text reveals (opacity + 4px rise, 180 ms). Progress as an underline growing under the item name.
- **macOS:** popover is a clean typographic list with SF Pro, bold device name, small-caps section labels. Settings is a classic macOS tabbed preferences window with generous spacing.
- **Android:** monochrome M3 scheme, editorial large title on Home ("MacBook Air" as the headline, status beneath), ink FAB for Send.

**Recommendation:** explore **Instrument** and **Ink** first. They fit "privacy-first, professional enough to charge for" best and are furthest from the Crossiva look. Mineral is the fallback if user testing shows the first two feel cold.

---

## 14. Privacy / security UX strategy

### Principles
1. **Show the outcome, not the mechanism.** Home shows *where* data travels and *that* it's protected. *How* lives one tap away.
2. **One persistent, honest indicator:** a PrivacyChip next to the device status.
3. **Never shimmer, pulse or animate a security claim.**
4. **Security events are moments.** Pairing verification and route changes get a clear, brief, human message.

### Wording

| Concept | Normal-user wording (Home/Popover) | Advanced wording (Privacy & security ▸ Details) | Where it lives |
|---|---|---|---|
| Peer-to-peer when local | "Nearby · Direct" | "When both devices are on the same network, data goes directly between them. It never leaves your network." | Chip; Device screen |
| Encrypted transfers | "Encrypted" (part of chip) | "Every transfer is encrypted and authenticated with keys created during pairing. Crossiva never sends unencrypted content, even as a fallback." | Chip tooltip; Privacy page |
| Verified device | "Verified" badge on device; "Paired since 3 Oct" | "This phone and Mac verified each other in person with Bluetooth and a one-time code. Only verified devices can send to each other." | Device screen |
| Local vs hybrid | Settings label: **"Sync when apart"** (off = Local only) | "When on, Crossiva can deliver items through its relay when your devices aren't on the same network. Content stays end-to-end encrypted; the relay only coordinates delivery." *(verify the exact cloud payload guarantees before shipping this sentence)* | Settings ▸ Privacy; onboarding finishing touches |
| No plaintext fallback | (not shown on Home) | "If a secure connection can't be made, Crossiva waits instead of sending unprotected." | Privacy page |
| Pairing verification | Onboarding: "Checking it's really your Mac…" → "Verified" | "Bluetooth proximity + code scan establishes a shared secret; future connections are re-verified." | Onboarding; Privacy page |
| Secure reconnect | Silent when OK. On failure: "MacBook needs to be paired again" | "The saved pairing couldn't be verified (for example after a reinstall or a security update)." | Re-pair state |
| Cloud for coordination | Chip: "Away · Encrypted"; approval prompt: "MacBook isn't on this network. Send 24 MB through Crossiva Relay?" | Region: "Relay region: Canada (data stays in this region)" | Transfer approval; Settings ▸ Advanced |

**Don't put these on Home:** AES/GCM, HMAC, nonce, GATT, TCP, port, IP, Firebase, Firestore, "HTTPS route", region codes.

---

## 15. Transfer UX strategy

### One model for every kind

Every item is a **Transfer** (see §12.3) rendered by one `TransferRow` / `ActivityRow`:

```
[type icon]  Title                                   [status/affordance]
             → MacBook Air · 2.4 MB · 42% · 18 MB/s
```

- **What:** type icon + human title (text snippet, "Verification code", file name, "Photo").
- **Direction + target:** arrow glyph + device name ("→ MacBook Air", "← Pixel 8"). Never "Sent to Mac" / "Received from Android" mixed strings.
- **Progress:** determinate bar for >1 MB; spinner-free for text (instant tick).
- **Outcome:** ✓ (subtle), or failure with reason + **Retry** (actually wired) / **Open** / **Show in Finder** / **Copy**.

| Kind | Live feedback | Done | Failed |
|---|---|---|---|
| Text | Android: none (avoid noise); Mac: menu bar glyph tick (200 ms) | Row in Activity | Row + Retry; Home issue if repeated |
| Code (OTP) | Mac HUD "Code from Pixel copied" | Masked in Activity (reveal on tap with auth optional) | Android notification "Couldn't send code — tap to retry" |
| Image | Thumbnail in row | Open/Copy | Retry |
| File | Progress row + system notification with Cancel | Open / Show in Finder / Show in Downloads | Reason + Retry (resume if supported) |
| Large file away from home | **Approval prompt everywhere** (Home "Now" slot, notification action, popover) | — | "Waiting for approval" phase visible |

### Ultra-Fast

Make it **automatic** and stop presenting it as a feature switch. Crossiva picks the larger chunk mode when link quality allows, and Activity can show a subtle "Fast transfer" note on completed large files. Keep an **Advanced** toggle "Allow high-speed transfers" (default on) as an escape hatch for flaky networks. It must be **shared** (one setting, both devices show the same value). *Do not change transfer behaviour in this phase.*

---

## 16. New onboarding flow

Today: Android 8 steps (Landing, Mode, Bluetooth, Pairing, QR, Local network, Connected, 6 permissions). Mac 8 steps (Splash, Landing, Mode, Discover, QR, WiFiConnect, Connected, Final), plus a possible app restart.

### Target: 4 steps on each side, done in about 60 seconds

```
MAC (onboarding window)                         ANDROID
───────────────────────                         ───────
1. Welcome                                      1. Welcome
   "Crossiva links this Mac with your phone."      "Your phone and Mac, as one."
   [Get started]                                   [Set up with your Mac]
2. Waiting for your phone                       2. Find your Mac
   Bluetooth explained → system prompt here        Nearby-devices permission explained → prompt
   "Open Crossiva on your phone and tap            Mac appears → tap
    your Mac." (+ "Get Crossiva for Android")
   ── phone presence ──► same window reveals code
3. Scan this code (QR, large, with Mac name)    3. Scan the code
   "Waiting for {Pixel 8}…"                        Camera prompt in context → auto-scan
   → "Verifying…" → "Verified"                     → "Verifying…" (merged with local route setup)
4. Finishing touches                            4. You're set — pick what syncs
   ☑ Open at login  ☐ Notifications               Clipboard (auto-send) · Codes · Background
   ☐ Share from Finder  Save files to: Downloads   each "Turn on" or "Not now" → Home
   [Done] → window closes, menu bar shows ✓
```

**Steps removed:**
- **Splash + duplicate landing:** removed. The menu bar icon appears instantly.
- **Mode selection:** removed from first run. Default is **Local** (privacy-first). "Sync when apart" is offered in Finishing touches or Settings. The Mac encodes mode in the QR, so Android never asks and there's no mismatch dialog.
- **Region picker / location prompt:** removed. Derive from Mac locale/time zone; editable in Settings ▸ Advanced; only relevant when "Sync when apart" is on. If changing it needs a relaunch, ask: "Crossiva needs to restart to switch regions. Restart now?"
- **Separate Discover → QR → WiFiConnect → Connected screens:** collapsed into steps 2–3 with in-place sub-states.
- **Permission wall:** replaced by optional capabilities. The app is usable with zero optional permissions (manual Send works).
- **"Connected" celebration screen:** a single success state inside step 3, about 1 s, no typewriter.

**Failure handling at each step:** Try again · Troubleshoot · (Android, step 3 in away mode) "Finish without local connection". Nothing kills the process; restarts are always confirmed.

---

## 17. What should be removed entirely

**Android**
- `Homescreen.kt`, `DashboardScreen.kt`, `DashboardViewModel.kt`, `DashboardState.kt`, `DeviceCard.kt`, `SyncControlsCard.kt`, `QuickActionsGrid.kt`, `RecentActivityList.kt`, `ConnectionRouteCard.kt`, `CrossivaNavBar.kt`, `Permission.kt`. First salvage these requirements into the backlog: reset-with-confirm, system status, trusted domains, version label, update untrusted-domain warning.
- `landing2` route / `LandingPage2`; `RecentSyncsCard`.
- `LiquidGlassNavBar` (`AppFloatingToolbar.kt`), `NavigationTab`, `ToolbarItem`, Lottie nav icons.
- Quick actions: **Send Test**, **Hotspot**, **Repair** (as a tile); the Re-pair pill on the device card.
- Top-bar **Buy Me a Coffee** and **Check for Updates** buttons (move updates to Settings ▸ About).
- Fake metrics: SPEED (idle), STATUS "Wi-Fi", HEALTH 100%, 13-segment bar, ACTIVE NETWORK heuristic.
- Diagnostics "Continue to Re-pair" behaviour (the console UI becomes Troubleshoot ▸ Details).
- Toast-based success/error messaging in flows.
- `MeshBackground` and all absolute-layout `DesignWidth/DesignHeight` scaffolding.
- Typewriter "You're Connected"; "Just Few Permissions" wall.
- The "custom/feedback" marketing push surface (or gate it behind an explicit opt-in).

**Mac**
- `HomeScreen.swift`, `NewHomeScreen.swift` (entire dashboard), `InnerGlassCard.swift`, `SplashScreen.swift` (+ `LandingScreenAnimatedContent`), `LandingScreen.swift`, `SyncMode.swift` (as a first-run screen), `BLEDiscover.swift` / `QRGen.swift` / `wificonnect.swift` / `ConnectedScreen.swift` / `Final.swift` as separate screens (logic stays, UI merges into the onboarding window).
- Popover: Ultra Fast toggle, Check for Updates row, Dashboard button, Re-pair button, shimmering encryption badge.
- Quick-action **RePair** tile and the "Reset Pairing" button next to "Clear History".
- "Learn More" / "About" no-op buttons; "Connected to 🇨🇦 server" pill; "France" fallback.
- `MeshBackground.swift`; fixed `590×590` frames.
- OTP bubble as a status-item click handler.

---

## 18. Inherited UI / assets to replace

Findings from byte-comparison with `/Users/sargun/Documents/Crossiva`:

| Category | Inherited items (identical to Crossiva) | Recommendation |
|---|---|---|
| **App icons** | Android `mipmap-*/ic_launcher*.png`, `ic_launcher_foreground/background.xml`, `playstore-icon.png`; Mac `AppIcon.appiconset`; `CrossivaShare/icon.icns` | **Replace** with a new Crossiva mark (highest-priority brand item). |
| **Logos** | `res/drawable/logo.png`, `res/raw/landing_logo.png`, `assets/Logo.svg`, Mac `logo.imageset`, README `assets/logo.png`, `title-light.svg`, `banner-dark.svg` | Replace. |
| **Illustrations / SVG icons** | All 40 SVGs in `res/raw` (landing, bluetooth, localnetwork, syncmode, history, home, permission icons), `res/drawable/*.xml` icons, Mac `Group`, `globe`, `macbook_badge`, `bluetooth_searching`, `check_circle`, `wifi.router` imagesets, `android.symbolset`, `mobile.symbolset` | Replace with a single new icon set (SF Symbols on Mac and Material Symbols on Android are acceptable bases). |
| **Animations** | `Bluetooth.lottie`, `Loading.lottie`, `Sync Data.lottie`, `arrow.lottie`, `hotspot.lottie`, `tick.json`; Mac `lock.json`, `Loading.json`, `DeviceSync.json`, `tick.json`; `nav_dashboard.json`, `nav_history.json` | Remove most. Replace the rest with native motion (no Lottie dependency for simple ticks/spinners). |
| **Third-party brand asset** | `bmc_logo.png` (Buy Me a Coffee) | Remove. |
| **Screenshots** | README `assets/*.png` (blescreen, historyscreen, homescreen, landingscreen, mac, otp, pairingpage, syncmode, syncmodemac, uft, file transfer) | Replace after redesign. They currently show Crossiva's UI as Crossiva's. |
| **Layouts** | Landing hero + 3 chips + Get Started; Sync Mode twin cards; "Find your Mac" BLE screen; pairing carousel; QR header card; local-network 3-step card; typewriter connected screen; stepwise permission card; 2×2 toggle grid; floating pill nav; Mac 590×590 bento dashboard; Mac QR screen with numbered steps | Replace (see §9/§10). |
| **Wording** | "ReImagined the Apple Way", "One Scan. Infinite Sync.", "Select your Sync Mode", "Hybrid Sync / Local Sync" card copy, "Find your Mac Nearby", "Just Few Permissions", "You're Connected", "Almost there. Just Need a few permissions", "Mac is Discoverable", "Launch Crossiva on your Android device and start a scan to bridge the gap", feature chips (Fast Transfer, Fully Encrypted, No Sign-up, Anywhere, Auto-Switch, Nearby Only, Fully Offline, 100% Private) | Rewrite with the new voice (§14, §16). |
| **Fonts** | Bundled `roboto_*.ttf` (Apache 2.0) | Replace per visual direction. Keep licence files for any bundled font. |
| **Colours/theme** | Periwinkle gradient `#91ACFD/#607DFE/#B1C2F6`, `#0A84FF` "Crossiva blue" (named so in code), default template `purple_*/teal_*` in `colors.xml` | Replace with new tokens. |
| **Preview/sample content** | "Bhanu's Pixel 8" (`MenuBarView.swift:435`), "github.com/bunty/crossiva" (`history.swift:77`) | Replace with neutral sample data. |
| **Code identifiers** (non-user-facing) | `CrossivaApp`, `CrossivaTheme`, `CrossivaNavigation`, `CrossivaServer`, `mac/Crossiva.xcodeproj` | Optional rename later. Not user-visible, so low priority. |

**Licence obligations:** keep `LICENSE` (MIT, © 2026 Bhanu) and the README provenance note. Add an in-app **Settings ▸ About ▸ Acknowledgements** page listing the Crossiva MIT notice and third-party licences (Lottie if retained, Coil, Accompanist, Firebase, fonts). Removing inherited *assets* does not remove the obligation to keep the MIT notice for inherited *code*.

---

## 19. STITCH / FIGMA DESIGN BRIEF

### Product description
Crossiva links one Android phone and one Mac so copied text, verification codes, images and files move between them instantly and privately. It works directly over the local network and Bluetooth, and can optionally relay through an encrypted, region-bound service when the devices are apart. There are no accounts and no setup beyond a one-time in-person pairing.

### Target user
People who move between an Android phone and a Mac all day: developers, designers, students, founders, ops people. They value speed and privacy, dislike cloud accounts, and will pay for a utility that "just works" and looks native on both platforms.

### Visual tone
Calm, precise, premium, native. Quiet surfaces, one accent, honest status. Explore the **Instrument** and **Ink** directions (§13) first. Avoid glassmorphism, neon, purple gradients, mesh backgrounds, heavy shadows and dashboard bento grids.

### Full proposed screen list
**Android:** Welcome · Find your Mac (incl. permission primer, Bluetooth off, not found) · Scan code (incl. camera denied, invalid) · Connecting (incl. failed) · You're set + Capabilities · Home (all link states) · Send sheet · Activity · Activity item sheet · Device · Settings · Privacy & security · Troubleshoot · Re-pair needed · Update sheet · Share target sheet · Forget-device dialog · Cloud-approval prompt · System notifications (transfer progress, file received, code sent, failure).
**Mac:** Menu bar icon states · Popover (unpaired, connected-nearby, connected-away, looking, unavailable, transferring, attention, re-pair, paused) · Onboarding window steps 1–4 (+ waiting/verifying/failed sub-states) · Settings window (General, Sync, Device, Privacy, Advanced, About) · Activity window · Code HUD · Update window · Troubleshoot sheet · Forget-phone alert · Share extension sheet · Notifications.

### Components needed
DeviceIdentity · StatusLine · StatusDot/Glyph · PrivacyChip · TransferRow · ActivityRow · IssueCard · SendAction · SettingRow (toggle/nav/value) · StepScaffold · PermissionPrimer · CodeToast/HUD · EmptyState · ConfirmDestructive · Menu bar template glyph set · App icon · Device glyphs (phone, laptop).

### States needed (design every one)
Link: connected-nearby, connected-away, looking, unavailable (×5 reasons), paused, needs re-pair. Transfer: queued, preparing, sending, receiving, awaiting approval, done, failed (retryable / not), cancelled. Permission: not asked, primer, granted, denied, permanently denied. Setup: each step's loading / error / success. Empty: no activity yet; unpaired. Update: available, downloading, verifying, ready, failed, untrusted source. Light **and** dark for all.

### Mobile viewport priorities
1. 412×915 (Pixel 8/9 class), the primary frame.
2. 360×800 (compact Android) for the tightest checks.
3. Font scale 1.3× and 2.0× variants of Home and Activity.
4. 600dp+ (foldable inner / tablet) Home: two-pane (Home | Activity).
5. Landscape for Scan code.

### Mac dimensions worth exploring
- Popover: **340 pt wide**, height 360–520 pt depending on state. Alternative 320 / 380 for density comparison.
- Onboarding window: **520×600 pt** (fixed width, flexible height). Alternative 600×560.
- Settings: standard tabbed preferences, **~560 pt wide**, height per tab.
- Activity window: 720×520 default, resizable, min 520×360.
- Code HUD: ~260×72 pt, anchored under the status item.
- Menu bar glyph: 18×18 pt template, @1x/@2x.

### Interaction principles
1. **One primary action per screen.** Secondary actions are visibly secondary.
2. **Status is a sentence.** Every status surface derives from one state model and never lies.
3. **Ask in context.** Permissions are requested at the moment of need, after a one-line why.
4. **Nothing destructive without confirmation.** Forget/clear always confirm and state the consequence.
5. **Every failure has a next step** (Try again / Fix / Troubleshoot).
6. **Native first.** Android uses M3 navigation, sheets, notifications and predictive back. Mac uses a menu bar extra, popover, Settings scene, ⌘, ⌘Q and standard alerts.
7. **Quiet by default.** Notify only for things the user didn't initiate or that took more than ~2 s.

### Motion principles
- Durations 120–240 ms. Ease-out for enter, ease-in for exit. Springs damped ≥ 0.85. No looping animation except an active progress indicator.
- Motion explains a state change (connecting → connected, item appears in Activity); it isn't decoration.
- Respect *Reduce Motion* / *Remove animations*: swap to cross-fades.
- No entrance stagger when switching views. Stagger only on first-run reveals, ≤ 3 items, ≤ 60 ms apart.

### Micro-interaction examples
- **Link forms:** on verify, the two device glyphs' connecting line draws in (200 ms), then the accent dot settles. Light haptic on Android.
- **Copy sent (Mac → phone):** menu bar glyph shows a 1-frame tick and fades back (no popover).
- **Code received on Mac:** HUD slides down 8 pt from the status item. Code masked "48•• •2", click or ⌘-hover to reveal, auto-dismiss at 5 s. Pauses on hover.
- **Transfer progress:** row's underline/bar grows; the menu bar glyph shows a thin ring. Completion flips to ✓ and the row becomes actionable (Open / Show in Finder).
- **Drop to send (Mac):** dragging files over the menu bar icon highlights it and shows "Send 3 files to Pixel 8" in the popover.
- **Away approval:** "MacBook isn't on this network. Send 24 MB through Crossiva Relay?" with Send / Not now. Choice remembered per session.
- **Forget device:** destructive button needs explicit confirm. Afterwards Home transitions to Welcome-like "Pair a Mac" state, not a crash back to onboarding.
- **Permission granted:** row toggles on with a check-in-circle morph. No confetti.

> Stitch prompts intentionally not generated in this phase.

---

## 20. Recommended implementation order

1. **Design tokens + primitives** (colour, type, spacing 4/8 scale, radii, motion) per platform. No behaviour change. Unblocks everything.
2. **Product state façade:** `CrossivaState` derived from existing managers (read-only adapters) with unit tests for the headline-status derivation and the 14 contradictions. No transport changes.
3. **Critical UX fixes in the existing UI** (small, safe diffs, ship before the redesign):
   1. Confirmations on every pairing-destroying action; route Android re-pair through `FirestoreManager.clearPairing`.
   2. Remove fake metrics; status from liveness only.
   3. Failure exits on Android local-network setup.
   4. Make the permission screen skippable.
   5. Surface cloud-approval globally.
   6. Replace process-kill/auto-restart with confirmed restarts.
   7. Show `repairNotice` wherever the user lands.
4. **Dead-code removal PR** (Android ~3.1k lines, Mac ~0.7k), after recording salvaged requirements.
5. **Mac menu bar rebuild:** always-present status item, new popover, Settings scene, launch at login. Retire `NewHomeScreen`.
6. **Android Home / Activity / Device / Settings rebuild** on the new state model.
7. **Onboarding rebuild** (both platforms, shared copy) including mode-in-QR and capability setup.
8. **Transfer UX + notifications** (unified rows, wired Retry, approval everywhere, Ultra-Fast → automatic + Advanced toggle).
9. **Brand asset replacement** (icon, glyphs, illustrations), Acknowledgements screen, README screenshots.
10. **Accessibility + localisation pass** (semantics, contrast, font scale, VoiceOver/TalkBack, reduced motion, string extraction to resources).

---

## 21. Estimated files / components affected

| Area | Files (approx.) | Nature |
|---|---|---|
| Android delete | 11 files (`Homescreen.kt`, `DashboardScreen.kt`, `DashboardViewModel.kt`, `DashboardState.kt`, `DeviceCard.kt`, `SyncControlsCard.kt`, `QuickActionsGrid.kt`, `RecentActivityList.kt`, `ConnectionRouteCard.kt`, `CrossivaNavBar.kt`, `Permission.kt`) | Removal (~3,100 lines) |
| Android rewrite | `MainActivity.kt` (nav graph), `newhomescreen.kt`, `HistoryScreen.kt`, `LandingScreen.kt`, `SyncMode.kt`, `BluetoothScreen.kt`, `PairingPage.kt`, `QRScanScreen.kt`, `CameraQRScanner.kt`, `LocalNetwork.kt`, `Connection.kt`, `Permissionpage.kt`, `DiagnosticConsoleScreen.kt`, `AppFloatingToolbar.kt`, `MeshBackground.kt`, `Theme.kt`, `ShareActivity.kt` | UI rewrite (~6,500 lines today) |
| Android touch (copy/notifications/state) | `NotificationHelper.kt`, `MacPushForegroundService.kt`, `ShareTransferService.kt`, `AndroidTcpReceiver.kt`, `UpdateNotificationManager.kt`, `LocalSyncManager.kt` (state exposure only), `db/HistoryRepository.kt`, `db/HistoryEntity.kt`, `DeviceManager.kt` (mode `unset`), `strings.xml`, `colors.xml`, `themes.xml` (both) | Wording, state adapters |
| Android new | `ui/state/CrossivaState.kt`, `ui/theme/*` tokens, `ui/components/*` (~12), `ui/screens/*` (~12), `ui/sheets/*` (~5) | ~30 files |
| Android assets | `res/raw/*` (40 SVG + 3 other), `res/drawable/*` (15), `mipmap-*` (16+), `assets/*.lottie` (5), fonts | Replace/remove |
| Mac delete | `HomeScreen.swift`, `NewHomeScreen.swift`, `InnerGlassCard.swift`, `SplashScreen.swift`, `LandingScreen.swift`, `MeshBackground.swift` | Removal (~2,000 lines) |
| Mac rewrite | `CrossivaApp.swift` (scenes, status item, activation policy), `ContentView.swift`, `MenuBarView.swift`, `SyncMode.swift`, `BLEDiscover.swift`, `QRGen.swift`, `wificonnect.swift`, `ConnectedScreen.swift`, `Final.swift`, `history.swift`, `ClipboardHistoryRow.swift`, `OTPNotificationBubble.swift`, `UpdateWindow.swift`, `MacDiagnosticConsole.swift`, `CrossivaShare/SharedViewController.swift` | UI rewrite |
| Mac touch | `PairingManager.swift` (notice persistence, state exposure), `ClipboardManager.swift` (history persistence decision), `MacUpdateManager.swift` (messages), `OTPNotificationManager.swift` (no click hijack) | State/copy |
| Mac new | `CrossivaState.swift`, `Settings/*` (~6 panes), `Onboarding/*` (~5 steps), `Popover/*` (~6 views), `DesignSystem/*` tokens | ~20 files |
| Mac assets | `Assets.xcassets` (all imagesets/symbolsets/AppIcon), `*.json` Lottie (4), `icon.icns` | Replace/remove |
| Docs | `README.md` screenshots, new Acknowledgements | Update |

Rough sizing: **~50 new UI files, ~35 rewritten, ~17 deleted, ~150 asset files replaced.**

---

## 22. Confirmation: no code changed

- No Kotlin, Swift, XML, resource, asset, navigation, build or project files were edited, renamed, moved or deleted.
- No commits were made.
- The only file created by this audit is **`CROSSIVA_UI_UX_AUDIT.md`** (this document) at the repository root.
- All pre-existing uncommitted changes in the working tree were left untouched.
