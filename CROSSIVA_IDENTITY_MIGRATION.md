# Crossiva identity migration

## Before inventory

Recorded before product changes. The detailed path/line inventory is in the local ignored `.firebase/git-review/identity-before.json`; source-controlled summary follows.

| Category | Matching source lines |
|---|---:|
| A. product/UI branding | 4 |
| B. Swift/Kotlin symbol | 105 |
| C. Xcode identity | 37 |
| D. Android identity | 1 |
| E. persisted state | 4 |
| F. Keychain | 0 |
| G. app group | 1 |
| H. Bonjour | 0 |
| I. Firebase/runtime | 15 |
| J. logs/events | 1 |
| K. updater/artifacts | 11 |
| L. docs/comments/tests | 427 |
| M. legal attribution | 1 |
| N. protocol compatibility | 26 |
| O. generated/build artifacts | 0 |

Generated/build outputs, dependency caches, `.git`, and ignored credential files are inventoried separately and are not rewritten.

## Exact migrations

- Product symbols and their references are now Crossiva-prefixed, including the Android application/theme/navigation/sender and macOS application/server/error types.
- `mac/ClipSync.xcodeproj` → `mac/Crossiva.xcodeproj`; shared scheme → `Crossiva`; targets → `Crossiva` and `CrossivaShare`.
- `mac/ClipSync` → `mac/Crossiva`, `mac/ClipSyncShare` → `mac/CrossivaShare`; application/server/entitlement filenames follow the product. The Swift property-list migration tool retains object IDs and verifies a parsed roundtrip before writing; it is idempotent.
- Active docs, scripts, comments, test descriptions, emulator project label and package metadata use Crossiva.
- Android package/application ID remains `com.singheverything.crossiva`; main/share bundle IDs remain `com.singheverything.crossiva` / `.share`; app group remains `group.com.singheverything.crossiva`.
- Bonjour remains `_crossiva._tcp`; Firebase regional app names remain `CrossivaUS` / `CrossivaIN`. Canada remains default and the shared Android FCM issuer.
- Real ignored Firebase files moved with their source folder, without content changes. Preparation/check tools and ignore paths now use the new folder.

## Persisted-state compatibility

Android imports accessible `clipsync_prefs_secure`, `clipsync_prefs` and `clipsync_history` into owned stores. Encrypted preferences are decrypted/re-encrypted only through the existing Android Keystore/EncryptedSharedPreferences APIs; no intermediate plaintext file is written. Old insecure Crossiva plaintext preferences are also imported into the encrypted store. Migration validates secret shape and complete paired state, synchronously writes, rereads, then clears the old store. Conflicts, corrupt records, failed writes and failed readback retain the old data. Cleanup interruption is safely retryable; current trust is never overwritten. The earlier recovery code that erased encrypted state and fell back to plaintext has been removed.

macOS imports `com.clipsync.encryption` into `com.singheverything.crossiva.encryption`. It handles encryption key and pairing ID as a group, preserves secret bytes and macOS ACL/accessibility attributes, verifies all new reads, and only then deletes old accounts. Save now uses an atomic update/add instead of delete-before-write. Conflict/access errors retain old accounts. Explicit unpair retires legacy import before deletion so inaccessible old entries cannot restore trust afterward. An accessible old `com.OP.ClipSync` defaults domain imports metadata; any old plaintext secret is written directly to Keychain and never to new defaults.

Platform limitation: the new Android application ID cannot read another application's private files or Keystore, and a macOS sandbox cannot read an unentitled old app-group container. These helpers migrate only stores legitimately accessible to the current app. No sandbox bypass, old app-group entitlement grant, forced Keychain access or secret export was added. Signed existing-installation verification is still required; restricted legacy stores remain intact rather than being claimed as migrated.

## Retained occurrences and legal provenance

Only exact, justified lines are listed in `identity-branding-allowlist.json`. Legal attribution is in `NOTICE`, unchanged `LICENSE`, and bundled `ThirdPartyNotices.md` resources. Protocol exceptions retain the TCP/BLE/pairing HKDF contexts, existing QR wrapper constant, and text-transfer sentinel. Migration exceptions retain legacy service/store/domain identifiers. Historical exceptions cover regression fixtures, the explicit migration utility, branding detector and this requested before/after inventory. New occurrences or duplicate allowed lines fail `tools/check_branding.py`; CI runs it through `.github/workflows/identity.yml`.

`CLS2`, `CLB2`, all wire layouts, direction binding, HMAC, timestamps, replay checks and setup-probe/ack framing remain unchanged. Golden-vector non-comment data is byte-for-byte identical to the pre-migration checkpoint; setup golden vectors pass on both platforms.

## Assets and generated artifacts

97 retained raster/vector/icon/animation assets were compared against their tracked pre-migration bytes and remain unchanged. Android launcher icons, Mac AppIcon catalog, `logo.imageset/Logo.svg`, share-extension `icon.icns`, root banners and screenshots remain for the separate visual design pass. No legacy-named active asset file/reference remains. Visual glyphs/raster artwork were not redesigned or certified as new branding.

A whole-tree path census found 374 legacy-named ignored build/cache paths after builds. These are stale build outputs/dependency or review artifacts, not active product paths; they are neither rewritten nor staged. The fresh compiled Mac executable/share extension and APK resources contain only justified migration/protocol strings and packaged legal notices.

## Verification results

- Android: 122 tests, zero failures; `assembleDebug` passed. APK package assertion: `com.singheverything.crossiva`. Routing/migration/TCP/BLE/setup fixtures passed.
- Mac: 534 checks passed, including actual migration in an isolated temporary Keychain containing public synthetic records. Three ad-hoc-signing fixture checks are explicitly skipped using `--skip-signing-fixtures`; no app signing occurs. Debug main app and embedded share extension built successfully through `mac/Crossiva.xcodeproj`, scheme `Crossiva`.
- Built main bundle/executable: `com.singheverything.crossiva` / `Crossiva`; extension: `com.singheverything.crossiva.share` / `CrossivaShare`. Both source entitlements use the owned app group and preserve sandbox capabilities.
- Functions: 14 tests passed. Firestore: 23 local emulator tests passed against `demo-crossiva`; only the branding comment changed in rules.
- Firebase config validation: real CA default and US/IN regional exports verified; no keys printed and all runtime configs remain ignored/untracked.
- Branding checker: zero unapproved source/path/resource occurrences; 47 exact justified lines retained. Fresh compiled resource scan: 18 legal/migration/protocol matches, zero unapproved strings. Final exact allowlist generated and tested; six negative/positive scanner regressions passed. `git diff --check` passed.
- No commit, staging, push, deployment, Auth/provider change, IAM change or app registration change.

## Reproduce

```sh
python3 tools/check_branding.py
python3 -m unittest tools.test_identity_scan
python3 tools/prepare_firebase_configs.py --check
python3 tools/run_mac_policy_checks.py --skip-signing-fixtures
xcodebuild -project mac/Crossiva.xcodeproj -scheme Crossiva -configuration Debug -derivedDataPath /private/tmp/crossiva-identity-derived CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO build
# From android/: ./gradlew :app:testDebugUnitTest :app:assembleDebug
```


## Physical-test artifacts

- Android: `/private/tmp/crossiva-identity/app-debug.apk`.
- Mac: `/private/tmp/crossiva-identity/Crossiva.app` (unsigned, includes CrossivaShare).
- A real existing-installation migration and physical pairing/setup retest remain pending. Tests do not claim access to another Android sandbox, an unentitled legacy app group, or the user's live Keychain.
