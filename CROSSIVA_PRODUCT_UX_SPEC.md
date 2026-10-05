# Crossiva Product & UX Specification (v1)

**Status:** Source of truth for Stitch/Figma exploration and later implementation.
**Builds on:** `CROSSIVA_UI_UX_AUDIT.md` (accepted findings).
**Scope:** Android app and macOS app (menu bar app + share extension).
**This document changes no code.** No UI, assets, navigation, security, BLE/TCP, Firebase, pairing or transfer code was modified while writing it.

### Tags used in this document

| Tag | Meaning |
|---|---|
| **VERIFY IMPLEMENTATION** | The spec depends on runtime behaviour that static reading couldn't confirm. Must be checked on device or in code before the design is final. |
| **SECURITY CLAIM — VERIFY BEFORE USE** | User-facing security or privacy wording that hasn't been verified end-to-end. It must not ship, appear in marketing, or appear in Stitch/Figma comps as final copy until verified. |
| **NON-UI CHANGE** `N#` | The UX needs a behaviour change below the UI layer. Each one is listed in the change register (§14.3). None is approved by this document. |
| ✅ **VERIFIED** | Confirmed by reading current code. File references are in Appendix A. |

---

## 0. Product definition in one paragraph

Crossiva keeps **one Android phone and one Mac** working as a pair. What you copy, the verification codes you receive, and the photos and files you send move between them quickly and privately. Nearby, it uses your local network and Bluetooth directly. Optionally, it can deliver encrypted clipboard items and codes through Crossiva's cloud when the devices are apart. Pairing is done once, in person, by scanning a code. There are no accounts.

**Design consequences:**
1. The product has exactly one relationship to show (this device ↔ the other device).
2. It has one stream of things that moved.
3. Everything else is settings.
4. It runs mostly in the background, so status must be honest and the quiet state must be beautiful.

---

## 1. Frozen product architecture

### 1.1 Architecture principles

1. **Status comes from evidence, never from credentials.** A stored pairing means *paired*, not *connected* (§2).
2. **One home per platform.** On Android that's the Home screen. On Mac it's the menu bar popover.
3. **Windows and screens open only for tasks that need them:** onboarding, Settings, full Activity, pickers, update.
4. **Nothing destructive happens in one tap.** Forgetting a device always confirms, and always tries to inform the other side and the cloud (§5).
5. **Permissions are tied to features**, asked when the feature is first turned on or used (§4).
6. **Diagnostics are support tooling**, reachable from Settings or a failure. They never open by default and never pair or unpair anything.

### 1.2 Android information architecture (final)

```
Android
├── Onboarding / pairing flow (full-screen, linear, 4 stages)  §3
│
├── Home  (root, the only top-level destination)
│   ├── Connection header  → tap opens Device
│   ├── Now slot (active / pending transfer, incl. cloud-approval)
│   ├── Attention list (only when issues exist)
│   ├── Send button        → Send sheet
│   ├── Recent activity (≤5) → "All activity" opens Activity
│   └── Top app bar: Activity icon, Settings icon
│
├── Activity        (pushed)   → Activity item sheet
├── Device          (pushed)   → Forget confirm dialog
├── Settings        (pushed)
│   ├── What syncs
│   ├── Notifications
│   ├── Privacy & security
│   ├── Advanced  (Sync when apart, region, transfer speed override, Troubleshoot)
│   └── About     (version, updates, acknowledgements & licences)
│
├── Transient UI: Send sheet, Cloud-approval sheet, Activity item sheet, Update sheet,
│                 Share-target sheet (over other apps), system notifications
├── Permission prompts: contextual primer sheets → system dialog / settings  §4
└── Failure / recovery: inline states on Home + Pair-again screen + Troubleshoot  §7
```

**Simplifications made, with the audit evidence behind each:**
- **No bottom navigation bar.** There are only two content destinations (Home, Activity). The floating "liquid glass" pill is an inherited Crossiva signature (audit §6). A two-tab bar costs vertical space for no gain.
- **No "Devices" tab.** v1 supports exactly one paired Mac. *Device* is a pushed screen reached from the connection header or from Settings ▸ Your Mac.
- **No separate Diagnostics destination.** Troubleshoot lives in Settings ▸ Advanced and is also offered from failure states.
- **Rejected alternative:** putting Activity inline on Home with no separate screen. Activity needs filtering, search and per-item actions (audit H8), which don't fit a home preview.

### 1.3 macOS information architecture (final)

```
macOS (menu bar app; no Dock icon except while onboarding/Settings window is frontmost — see 10.9)
├── Menu bar icon  (always present: paired or not)            §10.1
├── Popover  (primary daily interface)                         §10.2
│   ├── Header: other device + status line + route chip
│   ├── Now: active transfer / pending approval / incoming item
│   ├── Attention (only when needed)
│   ├── Recent activity (≤5)
│   ├── Actions: Send Files…, Pause/Resume syncing
│   └── Footer: Activity…, Settings…, Quit Crossiva
├── Onboarding / pairing window (first run, Pair again)        §3, §10.6
├── Settings window (⌘,) — General · Sync · Device · Privacy · Advanced · About   §10.7
├── Activity window (full history; opened from popover)        §10.8
├── Code toast (OTP HUD under the menu bar icon)              §10.4
├── Update window
├── Troubleshoot sheet (inside Settings ▸ Advanced only)
└── Share extension sheet (Finder/any app → Share → Crossiva)
```

**Removed:** the 590×590 dashboard window (`NewHomeScreen`) and every screen that existed only to support it. Nothing on it is unique except two items: the drag-to-send target (moved to the menu bar icon and popover) and the device battery chip (moved to the popover header, when known). No product reason to keep the window was found.

**Activity window decision:** keep it, but small and optional. The popover shows the 5 most recent items. People who search for an old link or code get a standard resizable window. Mac history is currently in-memory only (**NON-UI CHANGE N7**). Until persistence exists, the Activity window shows "this session" and says so.

---

## 2. Canonical connection state machine

### 2.1 Rules

- **R1.** Stored pairing credentials alone only ever produce `PAIRED_UNVERIFIED` (shown as "Not checked yet" or "Last seen …"), never "Connected".
- **R2.** "Connected" requires **authenticated contact evidence**: a message from the peer that passed authentication and replay checks, received within the freshness window `T_fresh` (proposed 60 s; **VERIFY IMPLEMENTATION**, tune on device). Alternatively, an open authenticated TCP session.
- **R3.** The UI reads one derived state per platform. No screen reads transport booleans directly.
- **R4.** Transfer state is a separate layer drawn on top of the connection state. A transfer failure doesn't change the connection state unless it carries connection evidence.
- **R5.** Onboarding uses its own state machine (§3.5). It never reads runtime connection state.

### 2.2 Evidence available today

| Evidence | Side | Status | Usable for "Connected"? |
|---|---|---|---|
| Authenticated, replay-checked BLE control message (`WakeupReceiver.apply` → `lastPing`) | Mac | ✅ VERIFIED authenticated | **Yes, once it carries a receive timestamp.** `WakeupPayload` has no timestamp today → **N1** |
| BLE notify subscription by a central (`hasAndroidSubscriber`) | Mac | Exists, not `@Published` | **Only if subscription is tied to the authenticated peer.** CBCentral identity alone is not authentication → **VERIFY IMPLEMENTATION** |
| `CrossivaServer.hasActiveClient` | Mac | Was sticky. **Fixed:** now true only while an authenticated TCP v2 connection is open; reset on disconnect, revocation and restart (`CROSSIVA_TRANSPORT_ARCHITECTURE.md` §7.1) | Only as "transfer in progress"; never as "connected" |
| Authenticated TCP v2 transfer success (HMAC header + AES-GCM chunks + replay cache) | Both | ✅ VERIFIED protocol | Yes, at transfer completion time |
| `MacPushReceiver.isSubscribed` (Android subscribed to the Mac's GATT notify) | Android | Exists, private | Shows BLE link-layer presence. Authentication of inbound pushes needs checking → **VERIFY IMPLEMENTATION** |
| Authenticated inbound BLE message from Mac (setting, push, pingAck) | Android | Parsed by `BleControlProtocol.kt` | Yes, if verified authenticated → **VERIFY IMPLEMENTATION** + timestamp **N1** |
| `ping` / `pingAck` message types | Protocol | ✅ Exist in `BleMessageType` (0x24 / 0x12) | Basis for an on-demand **liveness probe** when UI becomes visible → **N1** (direction/usage **VERIFY IMPLEMENTATION**) |
| Firestore listener healthy + pairing doc exists | Both (hybrid) | Mac monitors pairing doc ✅; Android doesn't ✅ VERIFIED | Gives "reachable via cloud" only, not "nearby" |
| Wi-Fi same-subnet heuristic (Android Home today) | Android | Heuristic | **No.** Context only ("Different Wi-Fi") |
| OS adapter state (Bluetooth on/off, Wi-Fi on/off, internet) | Both | OS APIs | Yes, for *unavailable(reason)* |

### 2.3 Canonical states

Priority order for the headline when several are true: `AUTH_FAILURE` > `PAIRING_IN_PROGRESS` > `UNPAIRED` > `PAUSED` > `TRANSFERRING` > `PERMISSION_LIMITED` (blocking) > `INTERRUPTED` > `RECONNECTING` > `CONNECTING` > `DISCOVERING` > `CONNECTED` > `REACHABLE_VIA_CLOUD` > `PAIRED_UNREACHABLE` > `PAIRED_UNVERIFIED`.
`TRANSFER_FAILED` is an overlay on whatever the connection state is.

| State | Evidence that enters it | Android displays | macOS displays | Allowed actions | Recovery action | Exits when |
|---|---|---|---|---|---|---|
| **UNPAIRED** | No pairing credentials stored | Onboarding (first run) or Home "No Mac paired" | Icon: outline glyph. Popover: "Set up Crossiva" card | Pair | — | Pairing completes → `CONNECTED` |
| **PAIRING_IN_PROGRESS** | Onboarding state machine active (§3.5) | Onboarding screens | Onboarding window. Icon: outline + busy | Cancel, Back | Try again | Success → `CONNECTED`; cancel → `UNPAIRED` |
| **PAIRED_UNVERIFIED** | Credentials exist, app just launched, no evidence yet, probe not yet run | Header: "{Mac}" + "Checking…" (≤ probe timeout) | Icon: neutral. Header "Checking…" | Send (queues), Settings | — | Probe result → `CONNECTED` / `PAIRED_UNREACHABLE`; evidence arrives |
| **DISCOVERING** | Probe or send started; looking for the peer over BLE / LAN (`DiscoveringMac`, BLE scan) | "Looking for {Mac}…" (subtle spinner in header) | "Looking for {Phone}…" | Cancel send | — | Peer found → `CONNECTING`; timeout → `PAIRED_UNREACHABLE` |
| **CONNECTING** | Peer found; authenticating / opening route (`Connecting`, `SendingWakeup`) | "Connecting to {Mac}…" | "Connecting…" | Cancel | — | Authenticated → `CONNECTED`; auth error → `AUTH_FAILURE`; timeout → `PAIRED_UNREACHABLE` |
| **CONNECTED** (nearby) | Authenticated contact within `T_fresh` via BLE or LAN (R2) | Header: filled signal dot, "Connected nearby". Route chip "Nearby" | Icon: solid glyph. "Connected nearby" | Send, Pause | — | Evidence ages past `T_fresh` → `PAIRED_UNVERIFIED` (silent re-probe); explicit failure → `INTERRUPTED` |
| **REACHABLE_VIA_CLOUD** (hybrid only) | No fresh local evidence; cloud listener healthy, pairing doc valid, internet available | "{Mac} isn't nearby · Text and codes sync via cloud" | "Away · Text and codes via cloud" | Send text/image (approval rules §6.6); files disabled with reason | "Connect to the same Wi-Fi to send files" | Local evidence → `CONNECTED`; cloud error → `PAIRED_UNREACHABLE` / `AUTH_FAILURE` |
| **TRANSFERRING** | ≥1 transfer in `preparing/sending/receiving` | Now slot shows TransferRow. Header keeps connection line | Icon: progress ring. Popover Now row | Cancel transfer, open item | — | All transfers terminal → previous connection state |
| **INTERRUPTED** | Was `CONNECTED`/`TRANSFERRING`; got an explicit failure signal: GATT disconnect, TCP error mid-transfer, Wi-Fi lost | "Connection to {Mac} dropped" (≤ 10 s, then `RECONNECTING`) | Same | Retry now | Auto-reconnect attempt | Reconnect starts → `RECONNECTING` |
| **RECONNECTING** | Automatic retry in progress after an interruption (**VERIFY IMPLEMENTATION**: no general auto-reconnect loop was found besides `MacPushReceiver` resubscription. May need **N1**) | "Reconnecting…" | "Reconnecting…" | Cancel, Troubleshoot | — | Success → `CONNECTED`; give up → `PAIRED_UNREACHABLE` |
| **PAIRED_UNREACHABLE** | Probe/send failed to find or authenticate the peer within timeout; or an OS adapter is off; or different network with no cloud route | "{Mac} isn't reachable" + reason line (see §7). Last seen time if known | Icon: dimmed glyph. Same copy | Try again, Troubleshoot, Send (queued if N5) | Reason-specific fix (turn on Bluetooth, join same Wi-Fi, open Crossiva on Mac) | Evidence arrives → `CONNECTED` |
| **PERMISSION_LIMITED** | A capability the user turned on lost its permission (Accessibility off, notification access revoked, Bluetooth permission revoked, notifications blocked) | Attention card per capability. Header unchanged unless blocking (Bluetooth permission = blocking) | Attention row (e.g. notifications off, Bluetooth denied) | Fix (opens the exact system screen), Turn feature off | Re-check on resume | Permission restored or feature turned off |
| **AUTH_FAILURE** (pairing invalid) | Authentication/replay rejection from a peer we're paired with; Firestore permission-denied on pairing (`handleCloudPermissionError`); pairing doc deleted remotely (Mac ✅ detects; Android ✗ → **N4**); restore check fails (`CloudPairingAuth.canRestore`) | Full Home state "Pair again with {Mac}" + reason. All sync stopped | Popover state "Pair again" + reason. Icon: attention | Pair again, Forget | Pair again (opens onboarding at stage 2) | New pairing completes |
| **PAUSED** | User paused syncing | "Paused" (inactive dot) | Icon: paused variant. "Syncing paused" | Resume | — | Resume |
| **TRANSFER_FAILED** (overlay) | A transfer reached `failed` | Activity row + (if user-initiated) Now slot shows failure with Retry for 10 s, then moves to Activity | Popover Now row, then Recent | Retry (if retryable), Dismiss | §6 | Retry starts or dismissed |

**Not invented:** this document defines no new transport behaviour. The states above need three signal-layer changes, listed as **N1** (timestamped authenticated-contact evidence + on-demand probe), **N4** (unpair propagation) and **N5** (transfer queue exposure).

---

## 3. Onboarding (maximum four stages)

### 3.1 Requirements (all satisfied)

| Requirement | How |
|---|---|
| No termination or relaunch as a normal step | Android doesn't start cloud services until a hybrid QR is scanned (**N2**). Mac decides region before cloud start (**N3**). |
| No region interruption | Region is derived from system locale before cloud start. It's editable later in Settings ▸ Advanced (**N3**). |
| No permission wall | Only Bluetooth (Android: Nearby devices) and Camera are asked during pairing, in context. Everything else is asked later (§4). |
| Mac QR carries what Android needs | ✅ VERIFIED: the QR carries `pairingId`, `macId`, `deviceName`, `secret`, `bleAuthToken`, plus `server` (region), `syncMode` and `macUid` when not local. Android parses `syncMode` (default local), `server`, `lanServiceName`, `capabilities`. **Android never asks for mode or region.** |
| Retry/back/recovery routes | Every stage has defined exits (§3.4). |
| Explicit completion | Stage 4 on both platforms is a completion state with the paired device's name. |

### 3.2 The four stages

| Stage | Mac (onboarding window) | Android (full-screen) |
|---|---|---|
| **1. Welcome** | "Crossiva links this Mac with your Android phone." One choice: **Sync when apart** (off by default, see Decision D1) with one-line explanation. [Continue] | "Your phone and your Mac, working as one." [Set up] · "How Crossiva protects your data" link |
| **2. Find each other** | "Open Crossiva on your phone and tap **{this Mac}**." Bluetooth primer → system prompt *here*. Shows a live "Waiting for your phone…" indicator + "Get Crossiva for Android" link/QR to store page (*not* the pairing code). | "Looking for your Mac…" Nearby-devices primer → system prompt *here*. List of found Macs (name + "Nearby"). Tap one. "Don't see it?" help sheet. |
| **3. Scan & verify** | After authenticated BLE presence (✅ existing gate: QR only presented after presence), the **same window** reveals the pairing code: "Scan this with {Phone}". Then "Verifying…" → "Verified". | Camera primer → system prompt *here*. Viewfinder auto-scans. "Verifying with {Mac}…": cloud pairing (hybrid) + local route check, shown as one progress. |
| **4. Done** | "Paired with {Phone}." Finishing touches (all optional, defaults shown): ☑ Open Crossiva at login (**N9**) · Notifications [Allow] · Share from Finder [Set up] · Save received files to: Downloads [Change]. [Done] → window closes, menu bar icon pulses once. | "Paired with {Mac}." Optional "Choose what syncs" list. Each row has its own Turn on / Not now: *Send what you copy automatically* (Accessibility) · *Forward verification codes* (Notification access) · *Stay connected in the background* (battery) · *Notifications*. [Go to Crossiva] → Home |

### 3.3 Perspective A: user starts on Mac

```
MAC                                              ANDROID
1 Welcome ─ Continue ─►                          (not installed)
2 Waiting for your phone
   "Get Crossiva for Android" ─────────────────► installs, opens
                                                  1 Welcome ─ Set up ─►
                                                  2 Looking for your Mac → [MacBook Air] tap
   ◄──── authenticated BLE presence ──────────────
3 Code revealed "Scan with Pixel 8"              3 Camera → scan
   Verifying… ◄──── pairing_ack / cloud ─────────    Verifying…
   Verified ✓                                        Verified ✓
4 Paired with Pixel 8 · finishing touches       4 Paired with MacBook Air · choose what syncs
   Done → menu bar ✓                                Go to Crossiva → Home (Connected nearby)
```

### 3.4 Perspective B: user starts on Android

```
ANDROID                                          MAC
1 Welcome ─ Set up ─►                            (not installed)
2 Looking for your Mac… (no results after 8 s)
   inline: "Install Crossiva on your Mac"
   [Share link] [Copy link]  — scanning continues
                                                  installs, opens → menu bar icon + window
                                                  1 Welcome ─ Continue ─►
                                                  2 Waiting for your phone (advertising)
   MacBook Air appears → tap ───────────────────►
3 Camera → scan  ◄────────────────────────────── 3 Code revealed
   Verifying…                                      Verifying…
4 Paired ✓                                        4 Paired ✓
```

### 3.5 Onboarding state machine and exits

| Stage/sub-state | Failure | User sees | Primary | Secondary |
|---|---|---|---|---|
| A2 permission | Nearby devices denied | "Crossiva needs Nearby devices permission to find your Mac." | Allow (re-request, or open App settings if permanently denied) | Back |
| A2 adapter | Bluetooth off | "Turn on Bluetooth to find your Mac." | Turn on (system intent) | Back |
| A2 scan | Nothing found in 8 s | Keep scanning + "Don't see your Mac?" checklist (Crossiva open on Mac, Bluetooth on, nearby) + install link | Keep looking | Help |
| A2 connect | GATT timeout / presence write failed | "Couldn't reach {Mac}. Keep it awake and nearby." | Try again | Choose another Mac |
| A3 camera | Denied | "Camera access is needed to scan the code on your Mac." | Allow / Open settings | Back |
| A3 scan | Invalid / not a Crossiva code | Inline banner over the viewfinder. **Camera stays on.** | (keep scanning) | Help |
| A3 verify | Cloud pairing failed (hybrid) | "Couldn't finish pairing. Check your internet connection." (no raw exception) | Try again | Pair without cloud (only if the Mac allows; needs a new code — **Decision D1**) |
| A3 verify | Local route not reachable | **Hybrid:** "Paired. {Mac} isn't on this Wi-Fi yet. Files will send once you're on the same network." → continue to A4. **Local:** "Paired, but {Mac} isn't reachable on this network." | Hybrid: Continue · Local: Try again | Troubleshoot |
| A3 BLE scan-ack failed | Ack not confirmed | Silent retry ×3 (✅ existing). Then "Make sure Crossiva is open on your Mac." | Try again | Back |
| M2 | Bluetooth permission denied / off | "Crossiva uses Bluetooth to find your phone securely." | Open Bluetooth settings | — |
| M3 | Phone presence lost before scan | Code hides. Back to "Waiting for your phone…" | — | — |
| M3 | Cloud pairing error | `pairingError` shown **in this window** | Try again | Use Local only (restart onboarding at M1) |
| Any | Window closed / app quit mid-flow | Next launch resumes at the last *incomplete stage*. Credentials from a half-finished pairing are discarded or completed (**VERIFY IMPLEMENTATION**: current `isPaired && !isSetupComplete` limbo, audit §12 #7) | — | — |

Onboarding never terminates the app.

**Restart rules:**
- If **N2** can't fully remove the hybrid→local restart, the restart may only happen *outside* onboarding (a Settings change). It must be confirmed: "Crossiva needs to restart to stop cloud sync. Restart now?"
- Region changes follow the same rule (**N3**).

---

## 4. Permission architecture

### 4.1 Android permission audit (minSdk 31, targetSdk 36)

| Permission | Code use found | Feature | Category | Ask when |
|---|---|---|---|---|
| `BLUETOOTH_SCAN` (neverForLocation), `BLUETOOTH_CONNECT` | BLE discovery, GATT, MacPushReceiver | Pairing, nearby link, Mac→phone push | **Core-required** | Onboarding A2, with primer |
| `BLUETOOTH_ADVERTISE` | Requested by `BluetoothScreen`/diagnostics. **No advertiser use found** | None | **Should not be requested** (remove from request list; manifest removal = **N8**) | Never |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (maxSdk 30) | Legacy | None (minSdk 31) | **Should not be requested** (inert; manifest cleanup N8) | Never |
| `ACCESS_FINE_LOCATION` | Requested on ≤API 30 path (unreachable on minSdk 31); diagnostics location check; SSID read for scan-ack/diagnostics | Optional Wi-Fi name in Troubleshoot | **Optional**, ideally **should not be requested** | Only from Troubleshoot ("Show Wi-Fi name") |
| `CAMERA` | `CameraQRScanner` | Scanning the pairing code | **Core-required** (no manual-code alternative today) | Onboarding A3, with primer |
| `POST_NOTIFICATIONS` | NotificationHelper, FGS, transfer progress | Transfer progress, received files, OTP confirmation, attention | **Feature-required** (strongly recommended) | A4 "Choose what syncs" row, or first file transfer |
| `BIND_ACCESSIBILITY_SERVICE` (user-enabled service) | `ClipboardAccessibilityService` detects copy events; Android 10+ blocks background clipboard reads | **Automatic** phone→Mac clipboard | **Feature-required**. Manual Send works without it | When user turns on "Send what you copy automatically" |
| `SYSTEM_ALERT_WINDOW` (Display over other apps) | Only *checked* (`PermissionHelper.isOverlayEnabled`); **no functional caller found** | Possibly a background-activity-start exemption for `ClipboardGhostActivity` | **VERIFY IMPLEMENTATION.** If an enabled Accessibility service already gives the exemption → **should not be requested**. If not → fold into the same "Send what you copy" setup as a second step | Only with the clipboard capability, if needed |
| `BIND_NOTIFICATION_LISTENER_SERVICE` (Notification access) | `EmailOTPListenerService` reads OTP-bearing notifications (incl. Google Messages MessagingStyle) | Forward verification codes (SMS-app and email/app notifications) | **Feature-required** | When user turns on "Forward verification codes" |
| `RECEIVE_SMS` | `OTPListeningService` (SMS_RECEIVED broadcast) | OTP from raw SMS when notification text is redacted | **Optional / distribution-dependent.** Google Play restricts SMS permissions to default-SMS-handler use cases → **Decision D3** | Only as an advanced fallback ("Also read codes directly from SMS"), after Notification access is on |
| `READ_SMS` | Declared/requested. No inbox read found; `getMessagesFromIntent` doesn't need it (**VERIFY IMPLEMENTATION**) | None found | **Should not be requested** | Never (pending verify) |
| `READ_MEDIA_IMAGES`, `READ_EXTERNAL_STORAGE` (≤32) | Only in dead `Permission.kt`. Received files saved via MediaStore (no permission needed on 29+). "Captures" syncs *copied* images (clipboard) | None | **Should not be requested** | Never |
| `NEARBY_WIFI_DEVICES` | Manifest says "for NSD and LocalOnlyHotspot". NSD removed, `startLocalOnlyHotspot` never called, Hotspot = "coming soon" | None in v1 | **Should not be requested** | Never (until a hotspot feature exists) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | PermissionHelper; diagnostics | Background reliability | **Optional** | When the user enables background features *and* a background delivery was missed, or via "Stay connected in the background" row |
| `REQUEST_INSTALL_PACKAGES` | In-app APK updater (update source currently unconfigured) | Self-update outside Play | **Optional / distribution-dependent** (Decision D3) | Only when the user taps Install on an update |
| `FOREGROUND_SERVICE(_CONNECTED_DEVICE)`, `INTERNET`, network/Wi-Fi state, multicast | Normal | Transport | Core (install-time, no prompt) | — |

### 4.2 Capability-based model

Users never see a permission list. They see **capabilities**, each mapping to zero or more permissions:

| Capability (user-facing) | Needs | Default |
|---|---|---|
| Pair and connect nearby | Nearby devices, Camera (once) | Required |
| Receive from your Mac (text, images, files) | Nearby devices; background reliability optional | On |
| **Send what you copy automatically** | Accessibility (+ overlay only if N8 verify says so) | Off until enabled |
| Send manually (Send button, Share sheet) | none | On |
| **Forward verification codes** | Notification access (+ SMS optional fallback) | Off until enabled |
| Notifications from Crossiva | Notifications | Asked at A4 or first transfer |
| Stay connected in the background | Battery optimisation exemption | Suggested after a missed delivery |

### 4.3 Contextual prompt pattern (Android)

1. User turns on a capability (A4 list, Settings ▸ What syncs, or an inline "Turn on" in Activity/Home attention).
2. **Primer sheet:** title = capability; 2 lines on what it does and what Crossiva can/can't see; [Continue] [Not now].
3. System dialog or the exact settings screen (Accessibility, Notification access, etc.).
4. On return: re-check. Success → row shows "On" with a quiet check. Failure → row stays off with "Not allowed · Open settings".
5. **Revocation:** re-checked on every app resume and on relevant service disconnect (`onListenerDisconnected`). If a capability is on but its permission is gone, Home shows an attention card (`PERMISSION_LIMITED`).

Primer copy for the three sensitive capabilities (privacy claims marked):

- **Accessibility:** "Android only lets apps see what you copy while they're open. With this on, Crossiva notices when you copy so it can send it to {Mac}. Crossiva doesn't read your screen or what you type." **SECURITY CLAIM — VERIFY BEFORE USE** (audit `accessibility_service_config.xml` event types/flags and `ClipboardAccessibilityService` handlers to confirm no content capture beyond copy detection.)
- **Notification access:** "To forward verification codes, Crossiva checks new notifications for codes. Notifications without a code are ignored and never leave this phone." **SECURITY CLAIM — VERIFY BEFORE USE** (OTP debug logging is metadata-only per `OTP_NOTIFICATION_PAYLOAD.md`. Confirm no non-OTP content is stored or sent.)
- **SMS (if kept):** "Some messaging apps hide codes in notifications. This lets Crossiva read the code from new texts as they arrive. Old messages aren't read." **SECURITY CLAIM — VERIFY BEFORE USE**

### 4.4 macOS permissions

| Permission | Use | Ask when |
|---|---|---|
| Bluetooth (TCC) | Advertising/GATT for pairing and nearby link. Currently triggered at **launch** by `WakeupReceiver.start()` | Onboarding M2 with primer. Starting the receiver at launch is what triggers the prompt early → **N9** (defer start until M2 for unpaired installs) |
| Notifications | Received files, OTP fallback, update. Currently requested **at launch** | Onboarding M4 "Notifications [Allow]" or first received file |
| Location | Region auto-detect on QR screen | **Never** (region from locale, **N3**) |
| Accessibility | Mentioned in `Final.swift` comments, not shown in UI. No requirement found | **Should not be requested** unless a feature is identified (**VERIFY IMPLEMENTATION**) |
| Share extension enablement | Finder sharing | M4 optional, or Settings ▸ General |
| Login item | Open at login (not implemented) | M4 default on (**N9**) |

---

## 5. Pairing & device lifecycle

### 5.1 Lifecycle states

`UNPAIRED → PAIRING → PAIRED (CONNECTED | REACHABLE_VIA_CLOUD | UNREACHABLE | UNVERIFIED) → FORGET_PENDING → UNPAIRED`
plus `PAIRED → AUTH_FAILURE → (Pair again) → PAIRING`.

### 5.2 Flows

| Flow | Trigger | UX | Required behaviour |
|---|---|---|---|
| **Pair** | Onboarding | §3 | Existing |
| **Paired but offline** | No evidence / probe failed | `PAIRED_UNREACHABLE` with reason + last seen | N1 |
| **Reconnect** | App foreground, popover open, network change, user Send | Silent probe. The header shows "Checking…" for at most ~3 s, then a result | N1 (probe); existing MacPushReceiver resubscribe |
| **Device unavailable** | Peer offline / different network / adapter off | Reason-specific line + fix (§7) | OS adapter state + N1 |
| **Credentials invalid** | Auth rejection, Firestore permission denied, restore check failed, pairing doc deleted | `AUTH_FAILURE` on **the screen the user is on** (Home / popover), not 3 screens deep. Persist the reason across restarts | Mac: persist `repairNotice` (**N4**). Android: detect pairing doc deletion + auth rejection (**N4**) |
| **Forget device** | Device screen ▸ Forget {Mac}…; Mac Settings ▸ Device ▸ Forget {Phone}… | Confirm dialog (5.3) → progress "Forgetting…" → result (5.4) | N4 |
| **Pair again** | From `AUTH_FAILURE`, or Device ▸ "Pair again" (replaces the existing pairing) | Confirm if a valid pairing exists ("This replaces your current pairing with {Mac}.") → onboarding stage 2 | Must run Forget semantics for the old pairing first (5.4) |
| **Partial cloud/local mismatch** | (a) local creds exist, cloud doc missing; (b) cloud doc exists, local creds missing; (c) one side forgot, the other didn't; (d) mode mismatch (one side hybrid) | (a) → `AUTH_FAILURE` "This pairing was removed on {other device}." (b) invisible to user; cleanup is a backend concern (scheduled cleanup **VERIFY IMPLEMENTATION**). (c) → see 5.4 delivery rules. (d) can't happen with mode-in-QR (§3) | N4 |

### 5.3 Confirmation copy (both platforms)

> **Forget {MacBook Air}?**
> Crossiva will stop syncing with this Mac and remove the pairing from both devices. You can pair again any time by scanning a new code.
> [Cancel] [Forget] (destructive style)

- There's no biometric gate by default. The current Touch ID-before-re-pair on Mac is replaced by a standard confirmation.
- Optional: macOS "Require password to forget devices" in Advanced (**Decision D5**).

### 5.4 No silent one-sided unpairing (hard rule)

When the user confirms Forget:
1. **Hybrid:** delete the cloud pairing document (`FirestoreManager.clearPairing` / `PairingManager.clearPairing`). The Mac already observes deletion ✅. **Android must also observe it (N4).**
2. **Nearby:** if the peer is reachable, send an authenticated, replay-protected **unpair** control message. This message type **doesn't exist today** (✅ VERIFIED `BleMessageType` has no unpair). → **N4** (protocol change; must reuse V2 authentication + replay protection; no legacy/plaintext path).
3. **Outcome screens:**
   - Both steps succeed (or the steps that apply to the mode succeed) → "Forgotten. {Mac} has been removed." → onboarding stage 1.
   - Peer not reachable (local) or cloud unreachable (hybrid) → **FORGET_PENDING** state: "{Mac} isn't reachable right now. Crossiva has stopped syncing and will finish removing the pairing next time they connect." Options: [OK] · [Forget on this phone only…].
   - **Forget on this phone only** needs a second confirmation: "{Mac} will still show this phone as paired until you forget it there too." Local credentials are then deleted.
4. While in FORGET_PENDING, all syncing is stopped. Only the minimum credentials needed to authenticate the unpair message are retained (**N4**; security review required).
5. The current Android path (`DeviceManager.clearPairing` from Diagnostics, local only) is **removed** (audit C4).

---

## 6. Transfer UX

### 6.1 One transfer model (presentation layer)

```
Transfer {
  id, kind: text | code | image | file
  direction: toPeer | fromPeer
  peerName
  title          // snippet / "Verification code" / file name / "Photo"
  size, count    // files: count when multi
  route: nearby | cloud      (shown only in item details)
  phase: idle | queued | preparing | sending(p, speed) | receiving(p, speed)
         | awaitingApproval(reason, size) | completed | interrupted | failed(reason, retryable) | cancelled
  startedAt, finishedAt
}
```

Exposing this needs **N5**. Today there's a single global `SyncState` on Android plus `AndroidTcpReceiver` flags, and global server flags on Mac.

### 6.2 Phase semantics and display

| Phase | Meaning | Android | macOS |
|---|---|---|---|
| idle | Nothing moving | Now slot hidden | No Now row |
| queued | Waiting for route/peer | Now slot: "Waiting for {Mac}…" + Cancel | Now row: same |
| preparing | Reading/staging file, opening route | "Preparing {file}…" indeterminate | same |
| sending / receiving | Bytes moving | Determinate bar, %, size "12 / 48 MB", speed (only for > 5 s transfers). System notification for > 2 s or backgrounded | Determinate bar in Now row + **menu bar ring** |
| awaitingApproval | Cloud route needs consent (§6.6) | Now slot card + notification with actions | Popover Now row + notification (if Mac originates cloud fallback, **VERIFY IMPLEMENTATION**) |
| completed | Done | Text: no notification. Files: "Saved to Downloads" notification [Open]. Now slot shows ✓ for 3 s then clears | Icon tick 600 ms. Files: notification [Show in Finder] |
| interrupted | Route dropped mid-transfer | "Connection dropped at 64%" [Retry] [Cancel] | same |
| failed | Terminal error | Reason + [Retry] if retryable | same |
| cancelled | User cancelled | Activity row "Cancelled", no notification | same |

### 6.3 Per-kind behaviour

| Kind | Send trigger | Live feedback | Completion | Failure |
|---|---|---|---|---|
| **Clipboard text** | Auto (if capability on) or Send ▸ Send clipboard | None on Android (avoid noise). Mac: icon tick | Activity row | Activity row "Not sent" + Retry; after 3 consecutive failures Home shows an attention card |
| **OTP / code** | Auto from notification/SMS | Android: no notification for success (Decision D4); Mac: **Code toast** "Code from {Phone} copied" (masked) | Mac clipboard holds code; Activity row masked | Android notification "Couldn't send code to {Mac}" [Retry] (time-sensitive; retry only within 5 min) |
| **Image** | Auto (copied image, "Images" capability) or Send ▸ Photo | Determinate if > 1 MB | Thumbnail row [Copy] [Open] | Retry |
| **Small file** (< 50 MB) | Send ▸ Files, Share sheet, Mac drag-to-icon / Send Files… | Determinate | Notification [Open]/[Show in Finder] | Reason + Retry |
| **Large file** (≥ 50 MB) | same | Determinate + speed + time remaining; keep-awake while active (✅ existing Mac power assertion) | same | "Interrupted at 72%" + Retry. Resume isn't supported → **VERIFY IMPLEMENTATION**; if unsupported, Retry restarts and copy says "Start over" |

**Files never use the cloud.** ✅ VERIFIED: Android `handleNoRoute` excludes files, and the Firestore rules deny the legacy `fileTransfers` collection. When there's no local route, file sends fail fast with: "Files only travel over your local network. Connect {Phone} and {Mac} to the same Wi-Fi, then try again." [Retry] [Troubleshoot].

### 6.4 Ultra-Fast: automatic

- ✅ VERIFIED: Ultra-Fast = 4 MiB AES-GCM chunks and larger socket buffers instead of 1 MiB. Confidentiality and integrity are unchanged (same TCP v2 framing). The Mac sets `UltraFastTransfer` back to `false` after every transfer; Android keeps its own copy set via BLE `setting`. That's a desync risk.
- **UX:** no user-facing switch. Activity item details may show "Fast transfer" on completed large files.
- **Rule (N6):** sender picks the large-chunk mode automatically for files ≥ 50 MB on a LAN route. It falls back to standard chunks on retry after an interruption. Both receivers must accept both chunk sizes (**VERIFY IMPLEMENTATION**: `TransferSecurityPolicy` on Mac; Android receiver equivalent).
- **Override:** Settings ▸ Advanced ▸ "Transfer speed: Automatic (recommended) / Standard only". This is a per-device setting with no BLE push, so it can't desync.

### 6.5 Retry and cancel

- **Cancel:** available in queued/preparing/sending/receiving. ✅ Cancel exists today (`cancelSend`, `cancelReceive`, Android cancel receivers).
- **Retry:** currently a no-op on both platforms (audit H8). Real retry needs the source to be retained:
  - text and codes: keep content for 5 min in memory, encrypted at rest if persisted.
  - files: persist a URI grant or re-pick.

  → **N5**. If the source is no longer available: "This file is no longer available. Choose it again." [Choose…].
- Retry never changes route silently. A failed nearby send doesn't turn into a cloud send without approval.

### 6.6 Large-item cloud approval (fixes audit C6)

**Today (✅ VERIFIED):**
- `handleNoRoute` puts non-file content ≤ 100 MB into `PendingCloudApproval`. A dialog exists only on the onboarding `LocalNetworkScreen`, so after onboarding the transfer stalls invisibly.
- `approveCloudTransfer` uploads `ClipboardAccessibilityService.lastSyncedContent`, **which may not be the pending item.** **VERIFY IMPLEMENTATION** (possible wrong-content send).
- The 100 MB threshold targets a single Firestore document, which has a ~1 MiB limit. **VERIFY IMPLEMENTATION**: large images may always fail via cloud.

**Specified behaviour:**
1. Text below a small threshold (Decision D6, proposed ≤ 64 KB) in hybrid mode → sends via cloud **without** a prompt. This matches the expectation of "Sync when apart".
2. Anything above the threshold (large text, images) → Transfer enters `awaitingApproval`:
   - Android Home Now slot card: "{Mac} isn't on this Wi-Fi. Send this photo (2.4 MB) through Crossiva cloud?" [Send via cloud] [Wait for Wi-Fi] [Cancel]
   - System notification with the same actions (works while backgrounded)
   - Share sheet: same choice inline
3. **Wait for Wi-Fi** keeps the item queued and sends automatically when local evidence returns (**N5**). Until N5 ships, this button is replaced by [Not now] → item becomes `failed(retryable)` with "Not sent — {Mac} wasn't on this network" + Retry.
4. Items above the cloud limit: "Too large to send through the cloud. Connect to the same Wi-Fi." No approval option.
5. Approval sends **exactly the pending item**, identified by transfer id (**N5**).
6. "Always send small photos through the cloud" toggle in Settings ▸ Advanced (default off).

---

## 7. Error and recovery matrix

"Diagnostics" = whether a *Troubleshoot* link is offered. Troubleshoot is read-only and **never** pairs or forgets.

| # | Failure | User-facing language | Primary action | Secondary | Diagnostics? | Destructive ever appropriate? |
|---|---|---|---|---|---|---|
| E1 | Bluetooth off (phone) | "Bluetooth is off. Turn it on to connect to {Mac} nearby." | Turn on | — | No | No |
| E2 | Bluetooth off / denied (Mac) | "Bluetooth is off on this Mac." / "Crossiva doesn't have Bluetooth access." | Open Bluetooth settings | — | No | No |
| E3 | Nearby devices permission denied | "Crossiva can't look for your Mac without Nearby devices permission." | Allow / Open settings | — | No | No |
| E4 | Camera denied | "Allow camera access to scan the code on your Mac." | Allow / Open settings | Back | No | No |
| E5 | Invalid QR | "That's not a Crossiva pairing code." (inline, camera stays on) | — | Help | No | No |
| E6 | Mac not found during pairing | "Can't find your Mac yet." + checklist | Keep looking | Install link | No | No |
| E7 | GATT/presence timeout | "Couldn't reach {Mac}. Keep it awake and close by." | Try again | Choose another Mac | After 2 failures | No |
| E8 | Cloud pairing creation failed | "Couldn't finish pairing. Check your internet connection." | Try again | Back | After 2 failures | No |
| E9 | Local route unreachable at end of onboarding | Hybrid: "Paired. Files will send once you're on the same Wi-Fi." / Local: "Paired, but {Mac} isn't reachable on this network." | Continue / Try again | Troubleshoot | Yes | No |
| E10 | Peer offline (paired) | "{Mac} isn't reachable. Make sure it's awake and Crossiva is running." | Try again | Troubleshoot | Yes | No |
| E11 | Different Wi-Fi (local mode) | "{Mac} is on a different network." | — | Troubleshoot | Yes | No |
| E12 | No internet (hybrid, apart) | "No internet connection. Crossiva will sync when {Mac} is nearby or you're back online." | — | — | No | No |
| E13 | Transfer interrupted | "Connection dropped at 64%." | Retry | Cancel | After 2 | No |
| E14 | Transfer failed (generic) | "{File} wasn't sent." + short reason | Retry | Details | Yes (from details) | No |
| E15 | File too large for cloud / file with no local route | "Files only travel over your local network…" | Retry | Troubleshoot | Yes | No |
| E16 | Cloud approval pending | §6.6 copy | Send via cloud | Wait for Wi-Fi / Cancel | No | No |
| E17 | Source file gone (retry) | "This file is no longer available." | Choose again | Dismiss | No | No |
| E18 | Disk full / save failed (receiver) | "Couldn't save {file}. Your {Downloads folder} may be full." | Show folder | Change location (Mac) | No | No |
| E19 | Auth rejected / replay rejected from paired peer | "{Mac} couldn't verify this phone. Pair again to keep syncing." | Pair again | Learn why | Yes (Details) | **Only** via Pair again (which runs Forget semantics with confirmation) |
| E20 | Pairing removed on the other device / cloud doc deleted | "This pairing was removed on {Mac}." | Pair again | Dismiss → unpaired Home | No | Local cleanup automatic (pairing already gone) |
| E21 | Cloud permission denied (security upgrade) | "Crossiva's cloud sync needs you to pair again after an update." (replaces the current "updated for security" wording) | Pair again | Learn more | Yes | Same as E19 |
| E22 | Accessibility revoked | "Automatic sending is off: Crossiva lost Accessibility access." | Turn back on | Turn feature off | No | No |
| E23 | Notification access revoked | "Code forwarding is off: notification access was turned off." | Turn back on | Turn feature off | No | No |
| E24 | Notifications blocked | "You won't see transfer alerts." (Settings only, not on Home) | Allow | — | No | No |
| E25 | Battery restricted + missed delivery | "Android may be stopping Crossiva in the background." | Allow background | Not now | Yes | No |
| E26 | Update check failed / source not configured | "Couldn't check for updates." (never "You're up to date") | Try again | — | No | No |
| E27 | Update download/verify failed | "The update couldn't be verified, so it wasn't installed." | Try again | Open release page | No | No |
| E28 | Share while unpaired | "Pair Crossiva with your Mac first." | Open Crossiva | Cancel | No | No |
| E29 | Mac share extension while app not running | Extension sheet: "Crossiva isn't running." | Open Crossiva | Cancel | No | No |
| E30 | Forget: peer unreachable | §5.4 FORGET_PENDING | OK | Forget on this phone only… (2nd confirm) | No | Yes, with double confirmation |
| E31 | Region/mode change needs restart | "Crossiva needs to restart to apply this change." | Restart now | Cancel | No | No |

**Diagnostics rules (fix for audit C3/M12):**
- Troubleshoot runs checks and shows results in human language. Each failing check has a *Fix* that opens the relevant setting or explains what to do.
- The raw log sits behind "Details", with a "Copy report" button. The report contains no IPs or device identifiers unless the user expands it (**Decision D7**).
- **No pairing actions in Troubleshoot. Ever.** If checks point to invalid credentials, the result says "Your pairing needs to be renewed" and the action is [Pair again…], which goes through the §5.3 confirmation.
- Mac Troubleshoot never tells the user to run phone diagnostics as a step.

---

## 8. Privacy & security UX

### 8.1 What the code supports (✅ VERIFIED)

| Topic | Verified fact | Evidence |
|---|---|---|
| Local transfer encryption | Local TCP v2: HMAC-SHA256-authenticated header, AES-256-GCM chunks with the pairing key, AAD binding, replay cache | `TcpFrameProtocol.swift/.kt` |
| BLE control messages | V2 messages authenticated and replay-checked before they change state on Mac | `WakeupReceiver.apply`, `BleRequestTracker` |
| BLE direct small payloads | Encrypted (`base64Encrypted` → `decryptChunk`) | `CrossivaServer.handleDirectBLEPayload` |
| Cloud clipboard content | AES-GCM with the pairing secret **before** upload. Android aborts if encryption fails (no plaintext fallback). Mac returns nil → no upload | `FirestoreManager.encryptData`, `ClipboardManager.encrypt/uploadClipboard` |
| Cloud OTPs | Encrypted (`encryptedOTP`). No plaintext fallback (Android). Hybrid only | `OTPNotificationService` |
| Cloud retention | Clipboard items deleted when older than 2 h (job hourly); OTP notifications deleted when older than 30 min (job every 30 min) | `functions/index.js` |
| Push wake-ups | FCM wake payload is `{type: "wake_up"}` only (no content) | `functions/routing.js` |
| Files | Never via cloud: Android excludes files from cloud fallback; rules deny `fileTransfers` | `LocalSyncManager.handleNoRoute`, `firestore.rules` |
| Pairing gate | Mac shows the pairing code only after authenticated BLE presence | `BLEDiscover` / `PairingPresencePresentation` |
| Cloud metadata visible to the service | pairingId, device IDs, **device names** (`sourceDeviceName`, FCM token doc `deviceName`), UIDs, timestamps, item type, app version | `firestore.rules` field lists |

### 8.2 Findings that limit what we may claim

1. **The QR "encryption" isn't secrecy.** It's wrapped with a fixed, app-wide key derived from a constant string (`"ClipSync-QR-Payload-V1-Secret-PassKey"`), and Android also accepts unprefixed plaintext QR payloads. The QR contains the pairing `secret`. Treat the on-screen code as **secret-bearing**. UX mitigations, with no protocol change:
   - Show the code only after BLE presence (✅ already the case).
   - Hide it as soon as pairing completes or presence is lost.
   - "Hide code" button.
   - Never include the code in screenshots in docs or marketing.
   - Copy: "Only scan this with your own phone."

   Security follow-up is out of scope here, but **do not claim the code is encrypted**. The plaintext-payload acceptance is a legacy path and should be reviewed by security, not restored or widened.
2. **"Local only" isn't currently network-silent on Mac.** The Mac configures Firebase at launch regardless of mode and makes a request to `https://www.google.com` (`FirebaseManager.testNetworkConnection`). Both apps include Firebase Crashlytics. Update checks use the network. → "Fully offline / no internet / 100% private / no cloud" claims are **not supportable** today. Making Local mode network-silent is **N10**.
3. **Region residency.** The default Canada Firebase app owns push/Crashlytics for all regions (`CloudAuth` comment). Regional projects hold Auth/Firestore. Don't claim "your data stays in your region" without qualification.
4. **"End-to-end encrypted" badge.** Payload encryption with a key held only by the two devices is plausible for clipboard and OTP cloud items. But "end-to-end" also requires that the cloud never holds the key. The `pairings` document fields (`proof`, `proofNonce`, members) suggest it doesn't, but this hasn't been confirmed. → **VERIFY**.

### 8.3 Approved vs. unverified wording

| Topic | Normal-user wording | Status |
|---|---|---|
| Local transfer | "Nearby, Crossiva sends directly between your devices over your network or Bluetooth." | OK (behavioural) |
| Local encryption | "Everything sent nearby is encrypted and checked so it can't be altered or replayed." | OK: ✅ TCP v2 + BLE V2. Confirm BLE direct-payload framing matches → minor VERIFY |
| No plaintext fallback | "If Crossiva can't send securely, it doesn't send." | **SECURITY CLAIM — VERIFY BEFORE USE** (verified for cloud uploads and TCP v2. Confirm every send path incl. BLE direct payloads and the share flow) |
| Cloud (when apart) | "When your devices are apart, text and codes can sync through Crossiva's cloud. They're encrypted on your device before upload and deleted automatically within a few hours." | **SECURITY CLAIM — VERIFY BEFORE USE** (encryption ✅. "within a few hours" matches 2 h + hourly job ≈ ≤ 3 h; codes ≤ ~1 h. Confirm Mac-originated items follow the same path) |
| "The cloud can't read your content" / "end-to-end encrypted" | — | **SECURITY CLAIM — VERIFY BEFORE USE** (§8.2 #4) |
| "The relay only coordinates delivery" / "payloads never touch the cloud" | **Must not be used.** Encrypted clipboard items and OTPs are stored in Firestore | ✗ False for hybrid |
| Files | "Files only travel over your local network." | OK ✅ |
| Wake-ups | "When your Mac needs your phone's attention, Crossiva may send a content-free wake-up through Google's push service." | OK ✅ (payload). The Advanced details page may name Firebase Cloud Messaging |
| Pairing | "You pair in person: your phone finds your Mac over Bluetooth, then scans a code that only appears once they've found each other." | OK ✅ |
| Verified device | "Only devices you've paired can send to each other." | **SECURITY CLAIM — VERIFY BEFORE USE** (true for TCP v2/BLE V2 authenticated paths. Confirm no unauthenticated legacy receive path remains, e.g. plain-JSON BLE is rejected ✅ on Mac; Android inbound VERIFY) |
| Local-only mode | "Local only: Crossiva doesn't use its cloud for syncing." | OK as worded (sync-scoped). **Do not** say "no internet", "fully offline", "100% private" (§8.2 #2) |
| Region | "Cloud sync region: Canada" (Advanced) | OK as a label. Residency claims → **SECURITY CLAIM — VERIFY BEFORE USE** |
| Permissions / OTP access | Primer copy §4.3 | Each marked **SECURITY CLAIM — VERIFY BEFORE USE** |
| History on device | "Activity is stored on this device. You can clear it any time." | OK. Note Android history is plain SharedPreferences today; "encrypted on device" is **SECURITY CLAIM — VERIFY BEFORE USE** until **N7** |

### 8.4 Where the information lives

| Level | Location | Content |
|---|---|---|
| Glance | Home header / popover header | Route chip: "Nearby" or "Via cloud". No crypto words. **No shimmer or animation on security labels.** |
| One tap | Privacy & security screen / Settings ▸ Privacy | 4 short sections: How pairing works · What's sent nearby · What's sent when apart · What stays on this device |
| Details | "Technical details" disclosure | Algorithms, retention jobs, metadata list (§8.1), region project. Wording only after the security review |
| Onboarding | One link on Welcome: "How Crossiva protects your data" | Same page as above |

Banned on primary surfaces: AES, GCM, HMAC, nonce, GATT, TCP, port, IP, Firebase, Firestore, FCM, "HTTPS route", region codes, "military-grade", "100% private".

---

## 9. Android screen specification

Common to all screens:
- M3 top app bar (no 48sp shadowed titles).
- Edge-to-edge with insets.
- Predictive back.
- Dynamic type up to 200%.
- No absolute positioning.
- All tap targets ≥ 48dp with role semantics.
- Light and dark themes.

### 9.1 Onboarding

| Screen | Purpose | Hierarchy / sections | Main CTA | Secondary | Empty | Offline | Error | Transfer |
|---|---|---|---|---|---|---|---|---|
| **O1 Welcome** | Explain in seconds | Wordmark → headline → 3 proof lines (Nearby & direct · Encrypted · No account) | Set up | "How Crossiva protects your data" | — | Works offline (local pairing) | — | — |
| **O2 Find your Mac** | BLE discovery | Title → instruction → device list → "Don't see your Mac?" | Tap a device row | Help sheet, install link | "Looking…" + after 8 s checklist | Bluetooth-off card (E1) | E3, E7 inline | — |
| **O3 Scan code** | Scan QR | Full-bleed viewfinder → "Scan the code on {Mac}" → torch | (auto) | Help | — | — | E4, E5 inline; camera stays live | — |
| **O3b Verifying** (state of O3) | Pair + check route | Device pair glyph → status line → 2 quiet steps ("Verified" · "Connected nearby") | — | Cancel | — | E8 / E9 | E8, E9 | — |
| **O4 Paired** | Completion + capabilities | "Paired with {Mac}" + verified mark → "Choose what syncs" rows (each Turn on / Not now) | Go to Crossiva | per-row | — | — | Row-level denied state | — |

### 9.2 Core

**H1 Home**
- **Purpose:** status at a glance + send.
- **Hierarchy:**
  1. Top app bar (Crossiva wordmark small; icons: Activity, Settings)
  2. **Connection header:** device glyph, Mac name (title), status line, route chip, last seen. Tap → Device
  3. **Now slot** (only when a transfer is active/pending/just finished)
  4. **Attention list** (only when `PERMISSION_LIMITED` or other issues)
  5. **Send** button (filled, full-width or extended FAB; Decision in Stitch)
  6. **Recent** (≤ 5 ActivityRows) → "All activity"
- **Main CTA:** Send.
- **Secondary:** Pause syncing (overflow), Activity, Settings, Device.
- **Empty (no activity):** "Things you copy and send will show up here." + "Send something now".
- **Unreachable:** header shows E10/E11/E12 copy. Send stays enabled; items queue or fail with a reason (N5). A Troubleshoot link sits under the header.
- **Error states:** `AUTH_FAILURE` replaces the whole body with the **Pair again** state (H1-R). Attention cards for E22–E25.
- **Transfer:** Now slot TransferRow with progress, Cancel; approval card (§6.6).
- **Must not contain:** toggles grid, speed/health stats, update/coffee buttons, Re-pair, Hotspot, "Send Test".

**H1-R Pair again (state of Home)**
- "This pairing with {Mac} can't be used anymore." + reason (E19–E21).
- Main CTA: Pair again.
- Secondary: Learn why, Forget.

**S1 Send sheet**
- Target header "To {Mac}" + route.
- Actions:
  - Send clipboard (with preview of the first line; hidden if empty)
  - Choose photos
  - Choose files (multi-select)
- Disabled state when unreachable and nothing can queue, with the reason line.

**A1 Activity**
- Top bar with search.
- Filter chips: All · Text · Codes · Images · Files (filter names must match the stored types; **N7** maps stored types).
- Rows grouped by day.
- **Empty:** "No activity yet."
- **Failed rows:** Retry inline.
- Overflow: Clear activity (confirm).
- **Offline:** list still available (local).

**A2 Activity item sheet**
- Preview (text, masked code with "Show", thumbnail, file icon + name) → meta (direction + device, time, size, route) → actions: Copy / Open / Share / Retry / Delete from activity.

**D1 Device**
- Large device name + glyph → status line + last seen → route → "Paired since {date}" → Security summary (link to Privacy) → **Pair again…** → **Forget {Mac}…** (destructive, bottom).
- Offline: shows last seen + Troubleshoot.

**ST Settings (root)**
- **Your Mac** (→ D1)
- **What syncs** (→ ST1)
- **Notifications** (→ system channel settings + in-app quiet options)
- **Privacy & security** (→ P1)
- **Advanced** (→ ST2)
- **About** (→ ST3)

**ST1 What syncs**
- Capabilities with state (§4.2).
- Direction rows: "Send to {Mac}": Text · Images · Codes. "Receive from {Mac}": Text · Images · Files.
- Each row shows "Needs permission" when relevant.

**ST2 Advanced**
- Sync when apart (with region, Decision D1)
- Cloud sync region (when apart is on)
- Transfer speed (Automatic / Standard only)
- Always send small photos through cloud
- Troubleshoot →
- Keep activity for: 7 days / 30 days / Forever (**N7**)

**ST3 About**
- Version
- Check for updates (honest states, E26)
- Acknowledgements & licences (includes Crossiva MIT notice)
- Support link (only if configured)

**P1 Privacy & security** — §8.4.

**T1 Troubleshoot**
- Run checks.
- Results list: Bluetooth · Nearby permission · Same network · Mac reachable · Background allowed · Notifications.
- Each result can have a Fix.
- Details (log) + Copy report.
- **No pairing actions.**

**U1 Update sheet**
- Version → notes → Download & install → progress → verify → install.
- Untrusted source warning (restore the allowlist behaviour from the dead `Homescreen.kt`).

**SH1 Share target sheet** (over the host app, `ShareActivity` becomes a bottom sheet)
- "Send to {Mac}" + item summary → [Send] → progress inline → "Sent" (auto-dismiss 1.5 s).
- Unpaired: E28.
- Unreachable: approval/queue rules.

**Dialogs**
- Forget confirm (§5.3)
- Forget-pending result
- Clear activity confirm
- Restart required (E31)
- Cloud approval (also as Now-slot card + notification)

**Notifications (channels)**
- *Transfers* (progress, received, failed)
- *Codes* (failure only by default)
- *Connection* (FGS; title "Crossiva" / text "Connected to {Mac}" or "Ready to receive from {Mac}"; **never "listening"**)
- *Updates*
- Remove the "Clipboard Synced" per-item notification (Decision D4).

### 9.3 Delete, don't redesign (Android)

Delete outright; nothing carries over except listed requirements:

| Delete | Requirement salvaged into new spec |
|---|---|
| `Homescreen.kt` | Reset with confirm → Forget (§5); System status → Attention cards; Trusted domains → Update source allowlist (U1); Version → ST3 |
| `DashboardScreen.kt`, `DashboardViewModel.kt`, `DashboardState.kt`, `DeviceCard.kt`, `SyncControlsCard.kt`, `QuickActionsGrid.kt`, `RecentActivityList.kt`, `ConnectionRouteCard.kt` | — |
| `CrossivaNavBar.kt`, `AppFloatingToolbar.kt` (`LiquidGlassNavBar`), `NavigationTab.kt`, `ToolbarItem.kt`, `nav_*.json` | — |
| `Permission.kt`, `Permissionpage.kt` | Capability model §4 |
| `LandingScreen.kt` (+ `LandingPage2`), `SyncMode.kt`, `BluetoothScreen.kt`, `PairingPage.kt`, `LocalNetwork.kt`, `Connection.kt` | Logic hooks only; UI replaced by O1–O4 |
| `DiagnosticConsoleScreen.kt` (UI) | Checks reused by T1 (`ConnectionDiagnostics` logic stays) |
| `MeshBackground.kt`, all `DesignWidth/DesignHeight` scaffolding | — |
| In `newhomescreen.kt`: `HomeContent`, private `ConnectionRouteCard`, `SegmentedProgressBar`, `SyncToggleCard`, `QuickActionsCard`, `RecentSyncsCard`, `GlassCard`, BMC/update buttons | `UpdateAvailableDialog` behaviour → U1 |
| `HistoryScreen.kt` UI | A1 |

Redesigned rather than deleted: `QRScanScreen` + `CameraQRScanner` (camera logic kept), `ShareActivity` (becomes SH1), notification builders (copy + channels), `Theme.kt` (new tokens).

---

## 10. macOS surface specification

### 10.1 Menu bar icon

- 18×18 pt template image. Custom glyph: two linked nodes, Crossiva mark derived (new asset). Not the clipboard SF Symbol.
- Must read correctly in light, dark, tinted and reduced-transparency menu bars. State is conveyed by shape, not colour (template images are monochrome).

| State | Glyph |
|---|---|
| Unpaired | Outline glyph |
| Paired, checking / unverified | Glyph at 60% opacity |
| Connected nearby | Solid glyph |
| Via cloud | Solid glyph + small cloud notch (or hollow second node) |
| Unreachable | Glyph with diagonal gap (dimmed) |
| Transferring | Glyph + circular progress ring (determinate) |
| Attention (permission, approval pending) | Glyph + small dot |
| Auth failure | Glyph + dot (same as attention; popover explains) |
| Paused | Glyph + pause bars |

- **Interactions:**
  - Left click toggles the popover. It's **always** the popover; the OTP toast never hijacks the click.
  - Right click opens a compact NSMenu: Send Files… · Pause/Resume · Settings… · Quit.
  - Drag files onto the icon → highlight → drop sends (**N9**: status-item drag destination).
- Tooltip: "Crossiva — {status line}".

### 10.2 Popover

- Width 340 pt. Height content-driven, 300–520 pt. `.transient` behaviour.
- System material only for the popover chrome; content sits on plain backgrounds.
- Keyboard: ⌘, Settings · ⌘Q Quit · ⌘O Send Files… · Esc closes.

**Layout (top → bottom):**
1. **Header:** phone glyph + phone name (semibold) / status line (secondary) / route chip (Nearby · Via cloud) / battery if known (from authenticated `deviceInfo`/ping; **VERIFY IMPLEMENTATION** freshness).
2. **Now** (conditional): incoming item, active transfer, approval, last-second result.
3. **Attention** (conditional): one row per issue with a Fix button.
4. **Recent** (≤ 5 rows): icon · title · direction arrow + time. Hover reveals actions (Copy, Show in Finder, Retry). Codes masked: click "Show".
5. **Actions:** Send Files… · Pause syncing (toggle row).
6. **Footer:** Activity… · Settings… · Quit Crossiva.

| Popover state | Content |
|---|---|
| **Idle / connected** | Header "Connected nearby"; Recent; Actions |
| **Unpaired** | Card: "Set up Crossiva with your Android phone" [Set up…] (opens onboarding window). Footer only Settings/Quit |
| **Checking** | Header "Checking…" with small progress (≤ 3 s) |
| **Offline / unreachable** | Header "{Phone} isn't reachable" + reason + [Try again]; Recent still visible; Send Files… disabled with "Connect to the same Wi-Fi to send files" |
| **Via cloud** | Header "Away · Text and codes via cloud"; Send Files… disabled with reason |
| **Active transfer** | Now: TransferRow (name, direction, %/size, speed, Cancel). Multiple: "3 files · 42%" expandable |
| **Incoming item** | Now: "Received from {Phone}: 'Meeting at 4…'" [Copy] (text auto-copied per setting) or file [Show in Finder]. Clears after 10 s |
| **Approval pending** (Mac→cloud, if applicable) | Now: approval card (§6.6) — **VERIFY IMPLEMENTATION** whether the Mac originates cloud fallback |
| **Needs re-pair** | Body replaced: "Pair again with {Phone}" + reason + [Pair again…] + "Forget instead" |
| **Paused** | Header "Syncing paused" + [Resume] |
| **Send action** | Send Files… opens `NSOpenPanel` (multi-select) attached to a small invisible key window (see 10.9), then shows progress in Now |
| **Settings** | Footer button / ⌘, → Settings window |
| **Quit** | Footer "Quit Crossiva". If a transfer is active, confirm: "A transfer is in progress. Quit anyway?" |

**Removed from the popover:** Ultra Fast toggle, Check for Updates row, Dashboard, Re-pair, shimmer "End to End Encrypted" badge, inline QR view.

### 10.3 Connected-device state (header detail)

- Line 1: phone name.
- Line 2:
  - "Connected nearby", or
  - "Away · via cloud", or
  - "Not reachable · last seen 12 min ago", or
  - "Checking…".
- Chip shows the route.
- Clicking the header opens Settings ▸ Device.

### 10.4 Code toast (OTP)

- Borderless panel anchored under the status item, 260×72 pt. Never steals focus.
- Content: "Code from {Phone} copied" + masked code "4 8 • • • 2" + ⌘V hint.
- Hover pauses the dismiss timer. Click reveals the full code for 5 s. VoiceOver announces "Verification code copied" (no digits unless the user reveals).
- Auto-dismiss after 6 s. Re-show from Recent (popover), not from the status-item click.
- If notifications are allowed and the Mac is locked or Do Not Disturb is on: fall back to a notification (**VERIFY IMPLEMENTATION**).

### 10.5 Recent activity & Activity window

- Popover shows 5 rows.
- **Activity window:** 720×520 default, resizable, min 520×360.
  - Toolbar: search + filter segmented control (All · Text · Codes · Images · Files).
  - Standard table with columns: Item · Direction · Time · Status.
  - Context menu: Copy, Show in Finder, Retry, Delete.
  - Clear Activity… (confirm).
  - Banner while N7 isn't done: "Activity is kept until Crossiva quits."

### 10.6 Onboarding window

- 520 pt wide, height 560–620 pt, not resizable. Standard title bar (title "Set up Crossiva").
- Bottom bar: Back (left) · primary (right).
- Stages M1–M4 (§3).
- The code view (M3): large QR (240 pt), phone name, "Only scan this with your own phone", [Hide code].
- Reused for **Pair again**: starts at M2 with header "Pair again with your phone".

### 10.7 Settings window (`Settings` scene)

| Tab | Contents |
|---|---|
| **General** | Open Crossiva at login (N9) · Show notifications for: Received files / Codes / Failures · Check for updates automatically + [Check Now] · Share extension status + [Set up…] |
| **Sync** | Send from this Mac: Text · Images. Receive from {Phone}: Text · Images · Codes · Files. Copy received text automatically ✓. Save received files to: [Downloads ▾] (moved from onboarding-only `FinalScreen`) |
| **Device** | Phone name · status · last seen · paired since · route · [Pair Again…] · [Forget {Phone}…] |
| **Privacy** | How Crossiva protects your data (§8.4) · Keep activity for (N7) · [Clear Activity…] |
| **Advanced** | Sync when apart · Cloud sync region (+ restart note E31) · Transfer speed (Automatic / Standard only) · [Troubleshoot…] (sheet) · Logs: [Copy Report] |
| **About** | Version · Acknowledgements & licences (Crossiva MIT notice) · Support (if configured) |

### 10.8 Troubleshoot sheet (Advanced only)

- Checks: Bluetooth · Wi-Fi · Crossiva receiver running (TCP listener) · Phone reachable (probe, N1) · Notifications · Share extension.
- No artificial delays (remove the nested `asyncAfter` pacing).
- No pairing actions. No instruction to run phone diagnostics as a step (it may be mentioned as optional).

### 10.9 When Crossiva opens a real window instead of the popover

Open a window when the task:
1. **Is multi-step or must survive focus loss:** onboarding, Pair again.
2. **Needs a system panel:** `NSOpenPanel` for Send Files. Present it from a temporary key window or app-modal. The popover is transient and would close.
3. **Needs a destructive confirmation:** Forget, Quit during transfer. Use an app-modal `NSAlert` with the app activated, not a popover-attached alert that can vanish.
4. **Is reading-heavy or long-lived:** full Activity, Settings, Privacy details, Update.
5. **The user explicitly asks:** Activity…, Settings….

Everything else (status, recent, quick send, pause, approve, incoming item) stays in the popover.

**Dock policy:** LSUIElement-style accessory app always. While the onboarding window is open, temporarily switch to `.regular` so it can be found in ⌘-Tab, then return to accessory on close (**VERIFY IMPLEMENTATION**: switching policy while windows are open). The policy is **not** tied to `isPaired` (audit §12 #8).

### 10.10 Share extension sheet

- Compact sheet (~360×200): "Send {n} files to {Phone}" + route + [Cancel] [Send].
- Unpaired → E28-equivalent.
- App not running → "Crossiva isn't running" [Open Crossiva] (**VERIFY IMPLEMENTATION**: launching the app from the extension previously triggered a cross-app data prompt and was removed).

---

## 11. Component system

### 11.1 Shared semantics (both platforms)

| Token / concept | Definition |
|---|---|
| **Status semantics** | `ok` (connected nearby) · `away` (via cloud) · `busy` (checking/connecting/transferring) · `attention` (needs user action, non-blocking) · `error` (blocking: auth failure, unreachable after user action) · `inactive` (unpaired, paused, unverified) |
| **Status rendering** | Always shape + text, colour third: ok = filled dot · away = hollow dot · busy = arc spinner/progress · attention = small triangle · error = filled square-ish badge with "!" · inactive = hollow grey |
| **Terminology** | Pair · Pair again · Forget · Connected nearby · Via cloud / Away · Not reachable · Checking · Paused · Send · Received · Code (not OTP in UI) · Activity (not History) · Sync when apart · Local only |
| **Never say** | Re-pair, RePair, Repair, Reset pairing, Unpair (UI), Hybrid, Ultra Fast, Captures, Screenshots (for clipboard images), Dashboard, Health, server, OTP (outside Advanced) |
| **Device identity** | Device glyph (phone / laptop / desktop Mac from model if available) + user's device name; never IPs |
| **Direction** | Arrow glyph + preposition: "To MacBook Air", "From Pixel 8" |
| **Spacing logic** | 4-pt base; component padding 12/16; section gap 24; list row min height 48dp (Android) / 28–36 pt (Mac rows) |
| **Radius logic** | Android: M3 shape scale (small 8 / medium 12 / large 16; sheets 28). Mac: system (popover rows 6, groups 10) |
| **Icon philosophy** | 1.5 px (Mac) / 2 dp (Android) stroke, geometric, squared terminals; outline default, filled = active/selected. Base sets: SF Symbols (Mac), Material Symbols Rounded weight 400 (Android); custom set only for brand glyphs (menu bar mark, device pair, route chip icons) |
| **Motion philosophy** | Motion explains a change. 120–240 ms, ease-out in / ease-in out, damping ≥ 0.85, no looping except active progress; respects Reduce Motion / Remove animations |
| **Typography personality** | Instrument (precise grotesk, tabular numerals for sizes/speeds/times) + Ink accents (serif display only for onboarding headlines and empty states) |

### 11.2 Components (shared concept → native implementation)

| Component | Android (Compose M3) | macOS (SwiftUI/AppKit) | States |
|---|---|---|---|
| ConnectionHeader | Custom row in `LargeTopAppBar` area | Popover header view | all §2.3 |
| StatusIndicator | 8dp shape + label | 8 pt shape + label | 6 semantics |
| RouteChip | `AssistChip` (no elevation) | Small rounded label (not a button pill) | nearby · cloud · none |
| TransferRow | `ListItem` + `LinearProgressIndicator` | Row + `ProgressView(.linear)` | all §6.2 |
| ActivityRow | `ListItem` (leading type icon, trailing status/time) | `List` row / `Table` row | sent · received · failed · cancelled · masked code |
| AttentionCard | `OutlinedCard` with action | Popover row with inline button | per issue |
| CapabilityRow | `ListItem` + `Switch` + supporting text | `Toggle` in `Form` | off · needs permission · on · denied |
| PrimerSheet | `ModalBottomSheet` | Onboarding step / sheet | — |
| ApprovalCard | `Card` with 3 buttons + notification actions | Popover Now row | pending · sending · declined |
| ConfirmDestructive | `AlertDialog` (error-coloured confirm) | `NSAlert` `.critical` style | — |
| EmptyState | Text + optional action (no illustration wall) | same | — |
| CodeToast | — (notification only, on failure) | HUD panel | shown · revealed · expiring |
| StepScaffold | Scaffold + bottom action bar | Window content + bottom bar | per stage |
| SettingsGroup | M3 list sections | `Form(.grouped)` | — |

**Not shared on purpose:** navigation patterns, sheet vs window, buttons' shape language, control sizes, list density, title styles, right-click menus, predictive back, tooltips.

---

## 12. Visual direction: Instrument, with Ink accents

### 12.1 Character

A precision utility you trust in the background. Quiet surfaces, hairlines instead of shadows, one signal colour reserved for "live", and confident typography. Ink contributes:
- an editorial serif for rare display moments
- rule-separated lists rather than card stacks
- ink-blue as the *away/cloud* route colour, so "via cloud" is visually distinct from "nearby" without alarm.

### 12.2 Tokens (proposed; contrast must be validated to WCAG AA before handoff is final)

| Token | Light | Dark | Use |
|---|---|---|---|
| `bg` | #F6F5F2 | #121314 | App background |
| `surface` | #FFFFFF | #1A1B1D | Sheets, grouped lists |
| `surface-2` | #EFEEEA | #222326 | Selected/hover rows |
| `hairline` | #DEDCD6 | #2E3033 | Dividers, outlines |
| `text-1` | #17181A | #EDEDEB | Primary |
| `text-2` | #5D6066 | #A5A8AD | Secondary |
| `text-3` | #8A8D93 | #74777C | Tertiary/meta (not for essential info) |
| `signal` | #0F7B6C | #3CC7B0 | Connected-nearby, primary CTA |
| `signal-container` | #DCEFEB | #133B35 | Chip/background for ok |
| `away` (Ink blue) | #2F4FB8 | #8FA8F0 | Via-cloud route |
| `attention` | #A15C00 | #F2A93B | Needs action |
| `error` | #B3261E | #F2867C | Blocking error / destructive |
| `focus` | #2F4FB8 | #8FA8F0 | Focus rings |

- **Android:** dynamic colour **off** by default (brand consistency); offer it as an option in Advanced (Decision D8).
- **Mac:** respect the system accent for standard controls (toggles, focus) and use `signal` only for status. Never tint all controls brand-teal.

### 12.3 Typography

| Role | Android | macOS |
|---|---|---|
| Display (onboarding headline, empty states) | Serif display: *Newsreader* / *Instrument Serif* candidate (OFL; licence check) | Same serif, onboarding window only |
| Title (device name, screen titles) | Brand grotesk candidate: *Inter* / *Geist* (OFL) or Roboto Flex | SF Pro (system). Don't bundle SF |
| Body / labels | Same grotesk; M3 type scale | SF Pro Text |
| Numbers (sizes, speeds, times) | Tabular figures | `.monospacedDigit()` |
| Code (OTP) | Grotesk, wide tracking, tabular | SF Pro Rounded or SF Mono for the code only |

Rules:
- No text shadows.
- No custom-named "SF Pro" font lookups.
- Max two weights per screen.

### 12.4 Surfaces, backgrounds, layout

- **Backgrounds:** flat `bg`. No gradients, mesh, blobs or glass.
- **Grouping:** whitespace and hairlines first; `surface` containers only for sheets and grouped settings.
- **Shadows:** none on Android lists; M3 elevation only for sheets/FAB. Mac uses system shadows only.
- **Pills:** only for the route chip and filter chips. No pill buttons for everything.
- **Illustrations:** none, except a single line-art device-pair mark used in onboarding, empty states and Forget-complete.

### 12.5 Must avoid

Glassmorphism; giant gradient hero cards; mesh backgrounds; Firebase-console look; bento dashboards; stat tiles (speed/health); excessive pills; AI-SaaS gradients/purple; Apple marketing layouts; any Crossiva layout with new colours (twin mode cards, numbered QR steps, typewriter, stepwise permission card, 2×2 toggle grid, floating nav pill).

---

## 13. Stitch / Figma handoff

### 13.1 Screens to design, with required states

**Foundations (frame 0):** colour tokens (light/dark), type scale both platforms, spacing/radius, status indicator set, icon samples, menu bar glyph set.

**Android (412×915 primary; check 360×800 and font 1.3× / 2.0×)**

| ID | Screen | Required states |
|---|---|---|
| O1 | Welcome | default · dark |
| O2 | Find your Mac | primer · permission denied · Bluetooth off · scanning (empty) · found (1 and 3 Macs) · connecting · timeout · not-found-after-8 s with install link |
| O3 | Scan code | primer · denied · scanning · invalid code banner · verifying · verified · cloud error · local-unreachable (hybrid continue / local retry) |
| O4 | Paired + choose what syncs | default · row turning on (primer sheet) · row denied · all skipped |
| H1 | Home | connected nearby · via cloud · checking · unreachable (×3 reasons) · paused · transferring (send) · receiving · approval pending · just completed · transfer failed · attention (Accessibility revoked; notification access revoked) · empty activity · unpaired (after Forget) |
| H1-R | Pair again | auth rejected · removed on Mac · cloud security re-pair |
| S1 | Send sheet | clipboard has text · clipboard empty · unreachable (disabled reason) |
| A1 | Activity | populated · filtered · search · empty · failed rows |
| A2 | Activity item sheet | text · masked code · image · file · failed |
| D1 | Device | connected · unreachable with last seen · via cloud |
| — | Forget dialogs | confirm · forgetting · done · pending (peer unreachable) · "this phone only" second confirm |
| ST, ST1, ST2, ST3, P1 | Settings set | default · capability needs permission · restart-required dialog |
| T1 | Troubleshoot | running · all good · issues with Fix · details expanded |
| U1 | Update sheet | available · downloading · verifying · failed · untrusted source |
| SH1 | Share sheet | ready · sending · sent · unpaired · unreachable/approval |
| N | Notifications | connection FGS · transfer progress · received file · failed · code failed · approval request |

**macOS**

| ID | Surface | Required states |
|---|---|---|
| M-icon | Menu bar glyph | 9 states (§10.1), light/dark/tinted menu bar, @1x/@2x |
| M-pop | Popover | unpaired · checking · connected idle · connected with recent · via cloud · unreachable · active transfer (1 / multiple) · incoming text · incoming file · attention · needs re-pair · paused · quit-during-transfer alert |
| M-on1–4 | Onboarding window | welcome (with Sync when apart off/on) · Bluetooth primer · waiting for phone · code revealed · hidden code · verifying · verified · cloud error · finishing touches |
| M-set | Settings (6 tabs) | each tab default; Device with Forget; Advanced with region restart note |
| M-act | Activity window | populated · empty · search · filtered · session-only banner |
| M-code | Code toast | appear · hover · revealed |
| M-up | Update window | available · downloading · verified ready · failed · up to date |
| M-ts | Troubleshoot sheet | running · results |
| M-share | Share extension sheet | ready · unpaired · not running |
| M-alerts | Forget confirm, Forget pending, Restart required | — |

### 13.2 Android-specific patterns

- M3 Large top app bar collapsing on Home.
- Modal bottom sheets for Send/item/approval/primers.
- `AlertDialog` for destructive actions.
- Predictive back.
- Extended FAB *or* full-width button for Send (explore both).
- Notification actions for approval/retry/cancel.
- Edge-to-edge.
- Material Symbols.
- Haptic on pair success and transfer complete only.
- Respect system font scale and dark theme.

### 13.3 macOS-specific patterns

- `NSStatusItem` template glyph.
- Transient `NSPopover` (340 pt).
- Right-click status menu.
- `Settings` scene with toolbar tabs.
- `NSOpenPanel`.
- App-modal `NSAlert` for destructive actions.
- Standard notifications with actions.
- Keyboard shortcuts (⌘, ⌘O ⌘Q, Esc).
- Hover-revealed row actions plus a context menu (never hover-only for essential info).
- VoiceOver labels on every row.
- System accent for controls.
- Vibrancy only in popover chrome.

### 13.4 Assets to create new

- Crossiva app icon (Android adaptive icon + monochrome themed icon; macOS app icon; share extension icon).
- Wordmark (light/dark).
- Menu bar template glyph set (9 states).
- Device glyphs (phone, MacBook, iMac/desktop).
- Device-pair line mark (onboarding/empty/forgotten).
- Route icons (nearby, cloud).
- Notification small icon (Android, monochrome).
- Store/README screenshots after build.

### 13.5 Inherited assets that must not be reused

Everything byte-identical to Crossiva (audit §18):
- launcher/mipmaps, `playstore-icon.png`, `logo.png`, `landing_logo.png`, `Logo.svg`
- all `res/raw/*.svg`, `res/drawable/*.xml` icons
- all Lottie/JSON animations (`Bluetooth.lottie`, `Loading.lottie`, `Sync Data.lottie`, `arrow.lottie`, `hotspot.lottie`, `tick.json/svg`, `nav_*.json`, Mac `lock/Loading/DeviceSync/tick.json`)
- Mac `Assets.xcassets` imagesets/symbolsets/AppIcon, `CrossivaShare/icon.icns`
- `bmc_logo.png`
- README screenshots/banners
- periwinkle gradient, `#0A84FF` "Crossiva blue"
- bundled Roboto styling choices
- copy: "ReImagined the Apple Way", "One Scan. Infinite Sync.", "Just Few Permissions", "You're Connected"

### 13.6 Prototype flows to build

1. **Mac-first pairing:** M1 → M2 → (Android O1→O2→O3) → M3 → M4/O4 → popover connected.
2. **Android-first pairing** with Mac not installed (install link) → same completion.
3. **Daily use:** copy on Mac → phone receives (no notification) → Activity row; phone shares a photo → Mac popover incoming → Show in Finder.
4. **Code:** SMS arrives → Mac code toast → paste.
5. **Large photo away from home:** Android approval card + notification → Wait for Wi-Fi → arrives home → sends.
6. **File with no local route:** honest failure → Retry after joining Wi-Fi.
7. **Mac offline:** Home unreachable → Troubleshoot → Fix.
8. **Permission revoked:** attention card → system settings → restored.
9. **Forget from Android** with Mac reachable (both clear) and unreachable (pending → this phone only).
10. **Auth failure → Pair again** (both platforms).

### 13.7 Design order

1. Foundations (tokens, type, status set, icon style, menu bar glyph exploration)
2. **Mac popover**: connected idle, unreachable, active transfer, unpaired
3. **Android Home**: connected nearby, unreachable, transferring, approval pending, attention
4. TransferRow / ActivityRow / ConnectionHeader component sheet (both platforms)
5. Onboarding Android O1–O4 and Mac M1–M4 (incl. failure states)
6. Device + Forget flows (both)
7. Activity (Android A1/A2, Mac Activity window)
8. Settings (Android ST*, Mac Settings tabs) + Privacy page
9. Code toast, notifications, share sheets
10. Troubleshoot, Update, remaining error states
11. App icon + final brand assets (parallel from step 1, locked by step 8)

---

## 14. Implementation sequencing

### 14.1 Phases

| Phase | Goal | Contents | Depends on non-UI changes |
|---|---|---|---|
| **1. State correctness** | Status never lies | Per-platform `CrossivaState` façade (read-only adapters over managers); stop deriving "Connected" from `isPaired`; stop reading sticky `hasActiveClient`; remove fake metrics from current UI; headline-status unit tests; persist Mac `repairNotice` | **N1** (timestamped evidence + probe), **N4** partial (Android detects pairing doc deletion) |
| **2. Navigation & architecture** | Fewer, correct surfaces | Mac: always-present status item, popover rebuilt on façade, Settings scene, activation policy decoupled from `isPaired`, OTP toast no click-hijack, retire `NewHomeScreen`. Android: new nav graph (Home hub + pushed screens); delete dead code (audit §17) | **N9** (status item always, launch at login, defer Bluetooth start) |
| **3. Onboarding** | 4 stages, no kills/restarts | Android O1–O4, Mac M1–M4, contextual permissions, mode/region from QR/locale | **N2** (Android mode `unset`, lazy cloud start), **N3** (Mac region before cloud start) |
| **4. Core surfaces** | Daily UX | Android Home/Send/Activity/Device; Mac popover states/Activity window; attention cards; permission revocation checks | — (N7 for persistent Mac activity) |
| **5. Transfer feedback** | Clear progress, approval, retry | Transfer queue presentation; approval everywhere; real Retry; automatic Ultra-Fast; notification channel rework | **N5** (queue/source retention/approve exact item), **N6** (automatic chunk selection) |
| **6. Settings & device lifecycle** | Forget/Pair again done right | Forget with propagation + pending state; Pair again; Settings content; Troubleshoot without pairing actions; update UX honesty | **N4** (unpair message + Android doc listener), **N8** (manifest permission cleanup), **N10** (Local mode network-silent, needed before privacy copy) |
| **7. Visual polish & assets** | Brand | Tokens applied, new icon set, app icons, menu bar glyphs, acknowledgements screen, README screenshots, accessibility + localisation pass | — |

### 14.2 Risk notes

- Phase 1 should ship first and alone. It fixes the most damaging trust issue (fake status) without moving screens.
- The critical audit fixes can ship as small patches inside Phase 1/2 before the redesign: confirmations, failure exits, approval visibility, no process kill. Some need N2/N5; the UI-only parts (confirm dialogs, removing the Diagnostics re-pair CTA, Retry hidden until N5) can ship immediately.
- Don't reskin old screens; replace them (audit §17).

### 14.3 Non-UI change register

None of these is approved here. Each needs its own design and security review.

| ID | Change | Why the UX needs it | Security considerations |
|---|---|---|---|
| **N1** | Record a receive timestamp for each authenticated peer message (Mac `lastPing` / Android inbound authenticated messages) and expose `lastAuthenticatedContact`. Add an on-demand liveness probe (existing `ping`/`pingAck`) when UI becomes visible. Optionally publish `hasAndroidSubscriber` *only* if tied to the authenticated peer | Honest Connected / Unreachable (§2) | Probe must use V2 authenticated, replay-checked messages; no new unauthenticated message; rate-limit |
| **N2** | Android: store sync mode as `unset` until a QR is scanned; don't initialise cloud services at app start when `unset`; initialise lazily for a hybrid QR (`CloudAuth.app` already lazy-inits, **VERIFY** FCM registration/auth work without restart) | Remove the Local-mode process kill (audit C1); mode comes from QR | Fail closed if mode storage unreadable (✅ current behaviour) |
| **N3** | Mac: decide region from system locale/time zone **before** Firebase start on first launch; no location permission; region change later = confirmed relaunch + Pair again (macUid is per project, **VERIFY**) | Remove mid-onboarding restart (audit C8) | Unknown regions must never silently select another project (✅ existing policy) |
| **N4** | (a) Android listens for pairing doc deletion and auth rejection → `AUTH_FAILURE`. (b) Android Forget uses cloud deletion (`FirestoreManager.clearPairing`), never local-only. (c) New authenticated **unpair** BLE/TCP control message for local mode. (d) FORGET_PENDING retention of minimal credentials. (e) Persist Mac `repairNotice` | No one-sided silent unpair (§5) | New message type must use V2 auth + replay cache; no legacy/plain-JSON acceptance; review credential retention in pending state |
| **N5** | Transfer queue with per-transfer IDs/phases exposed to UI; retain sources for retry (time-boxed); approval acts on the exact pending item (fix `lastSyncedContent` use, **VERIFY**); cloud size limit aligned with Firestore document limits (**VERIFY**); optional auto-send when local route returns | §6 | Retained content encrypted at rest or memory-only; never switch to cloud without consent; no plaintext path |
| **N6** | Automatic chunk-size selection per transfer (≥ 50 MB on LAN → 4 MiB); remove BLE `setting` push for Ultra-Fast or keep for override only; confirm both receivers accept both sizes | §6.4 | Chunk size must stay within `TransferSecurityPolicy` bounds; framing/auth unchanged |
| **N7** | Activity persistence on Mac; Android history encrypted at rest (Keystore-backed) with retention setting; codes stored masked or not at all; stored type taxonomy aligned to filters | Activity/Privacy | Treat history as sensitive; clear on Forget (Decision D2) |
| **N8** | Manifest/permission cleanup: drop `BLUETOOTH_ADVERTISE`, `NEARBY_WIFI_DEVICES` (until hotspot exists), `READ_MEDIA_IMAGES`, `READ_EXTERNAL_STORAGE`, `READ_SMS` (after verify), `ACCESS_FINE_LOCATION` (or Troubleshoot-only); confirm whether overlay is needed with Accessibility on | §4 | Reduces attack/privacy surface |
| **N9** | Mac: status item always present; launch at login (`SMAppService`); defer BLE receiver start until onboarding M2 for unpaired installs; status-item file drop; activation policy decoupled from `isPaired` | §10 | BLE advertising must still start before Android needs to find the Mac during pairing |
| **N10** | Mac Local mode: don't configure Firebase or call `google.com` probe; decide Crashlytics behaviour per mode/consent (both platforms) | Supports Local-mode privacy claims (§8.2) | — |

### 14.4 Security invariants to preserve (all phases)

1. TCP v2 framing: HMAC-authenticated headers, AES-256-GCM chunks, AAD binding, replay cache: unchanged.
2. BLE V2 control messages: authenticated and replay-checked; plain-JSON (old phone) messages stay rejected.
3. Cloud uploads (clipboard, OTP): encrypt-or-abort; **no plaintext fallback** anywhere.
4. Pairing code only presented after authenticated BLE presence.
5. Firestore rules field allowlists and member checks unchanged; legacy `fileTransfers` stays denied.
6. Cloud restore requires `CloudPairingAuth.canRestore`; permission-denied → re-pair, never silent retry with weaker checks.
7. Unknown regions never fall back to another project.
8. No legacy protocol behaviour restored; no authentication weakening; no replay-protection bypass for UX convenience (including the liveness probe and unpair message).
9. FCM payloads remain content-free wake-ups.
10. Update installs remain signature-verified (Mac `CodeSignatureVerifier`/`UpdatePolicy`); Android update source allowlist enforced in UI.

---

## 15. Decisions required before Stitch/Figma

| ID | Decision | Recommendation |
|---|---|---|
| **D1** | Default mode for new installs, and where the choice lives (mode must be fixed before the QR is generated) | **Local only by default**; "Sync when apart" as a single toggle on Mac M1 (off), changeable later via Settings ▸ Advanced, which requires Pair again |
| **D2** | Does Forget also clear Activity history? | Yes on both, with a checkbox "Also clear activity" default on |
| **D3** | Distribution: Google Play, sideload/GitHub, or both? Drives SMS and `REQUEST_INSTALL_PACKAGES` | If Play: drop SMS, rely on Notification access; drop in-app APK installer |
| **D4** | Notify on every received clipboard item / successful code? | No: success is silent; notify only files, failures, approvals |
| **D5** | Require Mac password/Touch ID to Forget? | Off by default; optional in Advanced |
| **D6** | Cloud auto-send threshold for text (no prompt) | ≤ 64 KB text; images always ask unless the user enabled "Always send small photos through cloud" |
| **D7** | Troubleshoot report contents (IPs, device names) | Redacted by default; expandable |
| **D8** | Android dynamic colour support | Off by default, optional toggle |
| **D9** | Brand typefaces (grotesk + serif) and licensing | Inter (or Geist) + Newsreader; both OFL |
| **D10** | Crashlytics in Local mode / consent | Ask once in Settings ▸ Privacy ("Share crash reports"); off in Local mode until consented |

---

## Appendix A: Verified implementation facts (as of this spec)

| Fact | Location |
|---|---|
| QR fields: pairingId, macId, deviceName, secret, bleAuthToken; + server, syncMode, macUid when not local | `mac/Crossiva/QRCodeGenerator.swift:84-99` |
| Android QR parse defaults: syncMode "local", region "CA", lanServiceName `_crossiva._tcp`, capabilities | `FirestoreManager.kt:112-160` |
| QR wrapping: fixed key from constant string; unprefixed payloads accepted as plaintext | `FirestoreManager.kt:86-110` |
| Android Firebase init only when mode == hybrid at app start; `CloudAuth.app` lazily initialises | `CrossivaApp.kt:40-70`, `CloudAuth.kt:23-48` |
| hybrid→local restart policy | `FcmTokenPolicy.requiresLocalRestart` |
| Mac Firebase always configured at launch; region fixed per process; `google.com` probe | `FirebaseManager.swift` |
| Crashlytics on Mac and Android | `CrossivaServer.swift:18,88`; `android/app/build.gradle.kts:6,96` |
| `hasActiveClient` sticky (fixed; see transport architecture §7.1) | `ActiveClientTracker.swift` |
| `lastPing` set only from authenticated V2 messages; no timestamp field | `WakeupReceiver.swift:330-395, 473-483` |
| No unpair message type | `BleControlProtocol.swift` `BleMessageType` |
| Mac observes pairing doc deletion; Android doesn't | `PairingManager.swift:210-226`; `FirestoreManager.kt` listeners (clipboardItems, legacy fileTransfers only) |
| Cloud fallback: non-file only, ≤100 MB, `PendingCloudApproval`; approval uploads `lastSyncedContent` | `LocalSyncManager.kt:175-186, 552-565` |
| Cloud encryption encrypt-or-abort | `FirestoreManager.encryptData`; `ClipboardManager.swift:220-240,374+`; `OTPNotificationService.kt` |
| Retention: clipboard 2 h (hourly), notifications 30 min (every 30 min) | `functions/index.js` |
| FCM wake payload content-free | `functions/routing.js:102` |
| `fileTransfers` denied by rules | `firebase/firestore.rules:156` |
| Ultra-Fast = 4 MiB chunks; Mac resets flag after each transfer; Android set via BLE setting | `CrossivaSender.kt:27-36`; `CrossivaServer.swift:540,1118`; `MacPushReceiver.kt:288` |
| TCP v2 framing (HMAC header, AES-256-GCM chunks, replay) | `TcpFrameProtocol.swift/.kt` headers |
| minSdk 31 / targetSdk 36 | `android/app/build.gradle.kts:15-16` |
| No BLE advertiser, no LocalOnlyHotspot start, no media-permission use in live code | repository search |

## Appendix B: Copy deck (core strings)

| Key | Android | macOS |
|---|---|---|
| status.connected | Connected nearby | Connected nearby |
| status.cloud | {Mac} isn't nearby · Text and codes sync via cloud | Away · Text and codes via cloud |
| status.checking | Checking… | Checking… |
| status.unreachable | {Mac} isn't reachable | {Phone} isn't reachable |
| status.paused | Paused | Syncing paused |
| status.repair | Pair again to keep syncing | Pair again to keep syncing |
| action.send | Send | Send Files… |
| action.forget | Forget {Mac}… | Forget {Phone}… |
| action.pairAgain | Pair again | Pair Again… |
| transfer.received | Received from {Mac} | Received from {Phone} |
| transfer.sent | Sent to {Mac} | Sent to {Phone} |
| code.copied | — | Code from {Phone} copied |
| fgs.text | Connected to {Mac} / Ready to receive from {Mac} | — |
| files.localOnly | Files only travel over your local network. | same |

---

*End of specification. No code, assets, navigation or security logic was modified; nothing was committed. The only file added is `CROSSIVA_PRODUCT_UX_SPEC.md`.*
