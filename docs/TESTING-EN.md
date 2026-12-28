[中文](TESTING.md) | **English**

# Testing and Device Verification Records

> **Recorded window**: 2026-10-27 to 2026-12-17 (with subsequent feature regression notes)
> **Scope**: Emulator and CI suites verify protocol logic and AOSP behavior; background policies, notification presentation, and lock-screen layouts vary across vendor-customized ROMs and require separate physical-device verification.

---

## 1. Automated Checks & Commands

Run all static checks, unit tests, and builds before submitting changes or cutting releases:

### 1. Full Local Checks
```sh
# Install dependencies and type-check
npm ci
npm run check

# Run Bridge server & MCP integration tests and build
npm test
npm run build

# Run Android JVM unit tests, Lint, and APK builds
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :demo:assembleDebug
```

Release builds additionally run `./gradlew :app:lintRelease :app:assembleRelease` (see [DEPLOYMENT-EN.md](DEPLOYMENT-EN.md) for signing environment variables). Audit version/versionCode, certificate match, non-debuggable flags, and release asset SHA-256 digests before distribution; test fixtures are compiled only into the separate `androidTest` APK.

### Standalone Executable & Container Smoke Tests

With Node.js 22, build a standalone SEA binary for the host OS/architecture and run isolated smoke checks:

```sh
npm run package:binary
node scripts/smoke-binary.mjs

docker build -t phone-bridge:local .
node scripts/smoke-container.mjs phone-bridge:local
```

`smoke-binary.mjs` copies the binary into an isolated temp directory without `node_modules` and strips Node.js from child `PATH`, verifying `init` non-overwrite, `serve`, pairing code rollover and replay rejection, hashed device identity, restart persistence, `stdio` MCP, and `revoke`. `smoke-container.mjs` uses isolated container/volume names and an ephemeral port to verify non-root UID, read-only rootfs, healthcheck, pairing, and config/identity persistence across container recreation before cleaning up. Neither touches existing production configs.

Standard CI runs binary smoke tests on Linux x64 and Windows x64 and container smoke tests on Linux x64. `distribution.yml` builds three-platform binaries and multi-arch container images on manual dispatch; on `v*` tag pushes it also builds and signs the Release APK in the protected `release` environment (verifying certificate continuity and non-debuggable flags), pushes container tags to `ghcr.io/hsd221/android-phone-bridge` (updating `:latest` only on stable `vX.Y.Z` tags), and creates a draft GitHub Release with the APK, three-platform binaries, and `phone-bridge-container.tar`.

### 2. Test Coverage Highlights
- **Bridge suite**: Starts ephemeral HTTP/WebSocket listeners and exercises both Streamable HTTP and `stdio` via the official MCP SDK client—covering one-time pairing codes, hashed identity persistence, unilateral revocation, Harness/phone isolation, Host/Origin checks, strict schema validation, timeout cancellation, late-reply dropping, and non-replay on disconnect.
- **Android JVM suite**: Fast headless tests covering default-deny policies, split read/operate grants, two-tier pauses, credential storage, request deduplication, expiry, clock skew tolerance, version comparisons, and notification summaries.

---

## 2. Android Emulator End-to-End Automation

> ⚠️ **Prerequisite**:
> **Emulator E2E scripts must ONLY run against a dedicated, clean test emulator (`emulator-*`).** They clear app data and inject mock locations—**do not run them against a personal phone**.

### 1. Standard E2E Loop
With an official Android 15 (API 35) x86_64 emulator running:

```sh
# Standard E2E suite (permissions UI, live refresh, UI perception, gestures, reconnect)
npm run test:android -- emulator-5554

# Full E2E including non-root Shizuku path (requires Shizuku running in the emulator)
npm run test:android -- emulator-5554 --shizuku
```

- **Permission management (`PermissionManagementTest`)**: 6 instrumentation tests covering search, multi-select across filters, rotation, batch actions, **Enable all listed apps**, keyboards, Allowlist/Blocklist/YOLO switching, list restoration, and notification filtering; with `--shizuku`, also verifies discovering at least one hidden package absent from the regular launcher list.
- **Network drop recovery**: Disables emulator Wi-Fi and cellular data mid-session, restores them without reopening the UI, and verifies automatic WebSocket reconnection and subsequent MCP execution.
- **Interaction design (`DesignImprovementsTest`)** uses a separate fixture over live MCP to check visible children under invisible parents, wrapper filtering, selection and check states, stability waits, batch conditions and the nearest clickable parent. It also checks long presses on controls and coordinates, `HOME`/`BACK`/`ENTER`/`TAB`, screenshot scaling ratios, package changes, per-app operation denials, and pauses.
- **Screenshot retries** use JVM `ScreenshotTest` to simulate window events during capture and compression, verifying a single retry and stops on changed windows, denials, and cancellation. `DesignImprovementsTest` simulates a same-window change during Android system capture. `DeviceSmokeTest` checks thumbnail output and app access denial with the option enabled.

### 2. Cold-Boot Background Recovery
```sh
npm run test:android:boot -- emulator-5554
```
- Injects test config and triggers `adb reboot`.
- After reboot—**without launching the main UI** (only unlocking a no-PIN test lock screen)—an external MCP client polls until `BootReceiver` restarts `BridgeService`, restores the Keystore-encrypted connection, and exercises Accessibility, background location, and app launching.

---

## 3. Automated Matrix & Verification Scope

| Suite | Environment & Scope | Entry Point |
| :--- | :--- | :--- |
| Bridge checks, tests & build | Node.js 22; Ubuntu & Windows; HTTP/stdio MCP, legacy error mapping, introspection, strict schemas & `outcomeUnknown` | `npm run check`, `npm test`, `npm run build` |
| Android JVM unit tests | JDK 17 / Gradle 8.11.1; policy, request gate, local credentials, semver comparison & call status | `:app:testDebugUnitTest` |
| Android Debug / Release builds | compileSdk 36 / targetSdk 35; Lint & Debug/Release/Test/Demo APKs | `:app:lintDebug`, `:app:lintRelease`, `:app:assembleDebug`, `:app:assembleRelease` |
| Emulator MCP & UI | API 35, 36, 36.1; permissions UI, call notifications, app updates, UI tree, screenshots, gestures, input, denials & reconnect | `npm run test:android -- <serial>` |
| Interaction refinements | Visible descendants under invisible parents, long-press, keys, scaling, foreground checks & pauses | `DesignImprovementsTest` (invoked by smoke) |
| Boot recovery & local unlock | Dedicated API 35 emulator; reboot background restore & synthetic lock-screen credentials | `test:android:boot`, `test:android:unlock` |
| Non-root Shizuku | Dedicated API 35 emulator, shell UID 2000; local unlock, fixed input channel, disconnect & fallback boundaries | `test:android:unlock:shizuku` |
| Clipboard & bounded media | Dedicated API 35 emulator; UID 2000 background clipboard, media permissions, size limits & MCP binary blocks | `test:android:data` |
| Bidirectional file transfers | Dedicated API 35 emulator, system folder picker, byte-for-byte copies, conflicts, thumbnail decoding and pauses | `test:android:data` |
| Release APK audit | Version/incrementing versionCode, cert continuity, non-debuggable flags, no test fixtures/configs, remote SHA-256 digest | Pre-release audit & post-upload verification |

Run logs for specific commits are available in [GitHub Actions](https://github.com/hsd221/android-phone-bridge/actions). Passing Lint indicates zero error-level blockers (existing warnings are still tracked per report).

Automated interaction suites run against dedicated AOSP emulators and synthetic fixtures; vendor ROM behavior (such as HyperOS/MIUI), long-term Doze sleep, cellular handoffs, and native Windows 11 host setups require hardware validation.

> **CI Note**: GitHub Actions installs `platform-tools`, `platforms;android-35`, `platforms;android-36`, and `build-tools;35.0.0`. Bridge runs on Ubuntu and Windows; Android builds Debug/Release + Lint; the emulator matrix covers API 35, 36, and 36.1, with API 35 additionally running boot recovery, local unlock, non-root Shizuku, and clipboard/media suites.

---

## 4. Physical Device Manual Acceptance (10 Steps)

When validating on a physical Android phone:

1. **Start & Pair**: Launch Bridge, connect your MCP harness, generate a pairing code, install the main APK, and complete pairing.
2. **Verify Default-Deny**: Before enabling any tool toggles, verify `phone_status` succeeds (exempt from tool toggles) while `phone_location`, `phone_ui`, etc. return `CAPABILITY_DENIED`.
3. **System Grants & Tools**: Enable desired tools, Accessibility, precise/all-time location, and notifications; on Android 15 or vendor ROMs, allow the system launcher (e.g., `com.android.launcher3` or vendor launcher) and `com.android.systemui` when window checks report `APP_DENIED`.
4. **Demo App Round-Trip**: Build or download `demo-debug.apk` from CI artifacts, or substitute a built-in app such as Calculator. Grant read + operate access and run `phone_open_app` → `phone_ui` → `phone_input` → `phone_tap` → `phone_ui`.
5. **Security Boundary Checks**: Switch to an unauthorized app, open a soft keyboard, or view a password/secure screen and confirm screenshots and taps are blocked.
6. **Instant Pauses**: Tap **Pause operations** in the notification shade (reads continue, actions fail) and **Pause all** (everything except `phone_status` fails).
7. **Network Handoff & Anti-Replay**: Drop Wi-Fi or switch to cellular mid-request and verify incomplete actions are not replayed after reconnect.
8. **Unpairing**: Tap **Unpair** online and offline; verify immediate disconnection and rejection of revoked credentials.
9. To test **Shizuku enhancement**, start non-root Shizuku, enable the feature, verify availability with `phone_status` and `{"compact":false}`, and test Shizuku app launch and input paths.
10. **Compatibility Log**: Record device model, ROM version, latency, and battery optimization settings.

---

## 5. System Boundaries

1. **Privilege boundaries**: No root exploits, no generic Shell tool, and no silent scraping of SMS, private app databases, or unauthorized storage.
2. **Accessibility visibility**: UI inspection relies on Android's Accessibility APIs; apps or secure surfaces hiding accessibility nodes are unreadable.
3. **Non-transactional dispatch**: Android UI/gesture dispatch cannot be rolled back once handed to the OS; validate workflows in the demo app before authorizing sensitive apps.
4. **Vendor background policies**: Real devices require manual auto-start and battery-optimization exemptions from the user for persistent background operation.

---

## 6. Versioned Regression Notes (0.2.0 – 0.4.0 Highlights)

- **0.2.0 Native Views UI** ([ANDROID-UI-EN.md](ANDROID-UI-EN.md)): Verified on dedicated API 35 emulator across 3 permission groups (atomic batching, multi-select across search/rotation, **Enable all listed apps** scope, system settings refresh), 6 frontend behavior groups, `AppUpdatesTest` / `AppUpdateUiTest` (mocked release feed, rotation dedup, foreground-deferred prompts, constrained repo URLs), 8 viewport/font/landscape/IME layout configurations (`411dp` light/dark, `320x640dp` font 1/1.5/2, `640x360dp` font 1/2, expanded search keyboard), and touch/remove-animation motion checks.
- **0.3.0 Local Unlock (`test:android:unlock`)**: Verified on AOSP API 35 for system-dismiss, numeric PIN, text password, and 3x3 pattern via live MCP, default-deny & standalone toggle isolation, encrypted local storage, intersecting third-party overlay rejection prior to entry, and persistent retry blocking after failure/cancellation. Real-device HyperOS 3.0.307 tests on Redmi K70 (up to `0.3.0-pre.5`) revealed vendor keyguard layouts (`back_control_missing` / `cancel_button` empty-input control) requiring MIUI auto-confirm layout compatibility (`back_button` / `cancel_button` + `delete_button` checks); AOSP emulator and JVM unit tests cover those models/executors, while physical vendor ROMs still need on-device verification.
- **Non-root Shizuku Local Input (`test:android:unlock:shizuku`)**: Uses fixed SHA-256 verified Shizuku 13.6.0 under shell UID 2000 on dedicated API 35 emulator, asserting `path=shizuku` for PIN, password, and pattern, Binder-death latch preservation, clean Accessibility fallback when stopped before input, and accessibility flag restoration.
- **Tool Call Status & Live Updates**: Verified via `ToolCallStatusTest`, `ToolCallNotificationTest`, `NotificationSystemUiTest` (disabling only **Phone Bridge connection** keeps service running and clears **Tool call status** 5 seconds after last call), and `NotificationPermissionTest` across API 35, 36, and 36.1.
- **QR Pairing & Distribution Smoke**: Verified ANSI QR reconstruction via `npx tsx scripts/generate-qr-camera-fixture.ts /tmp/phone-bridge-qr-camera.png` and emulator `-camera-back imagefile:<abs-path>` → Camera2 YUV → ZXing → `MainActivity` confirmation dialog (`PairingQrUiTest#cameraImageQrReturnsToTheSameConfirmationFlow`), plus isolated standalone binary and Docker Compose smoke tests. UI layout visual dumps can be reproduced on an unpaired dedicated emulator via `FrontendInteractionTest#captureUnpairedScreensForVisualReview` (`-e permissionUiTest true -e captureUi true`).
- **Background Clipboard & Bounded Media (`test:android:data`)**: Verified on API 35 (`0.3.1-pre.1`) via `ClipboardTest` (foreground native vs. background UID 2000 Shizuku reads, 10,000-unit truncation, non-text URI refusal, lock-screen denial, `CLIPBOARD_UNAVAILABLE` on null) and `MediaReadTest` / `MediaContentTest` (synthetic PNG/HEIC/MP4 byte-for-byte via `MediaStore` and MCP image/resource blocks, exact cap and oversize rejection, MIME checks, and pause/cancel enforcement).
- **Compound Gestures, Batching & Compact Targeting (`0.3.1-pre.2` – `0.4.0`)**: Bridge suites, Android JVM suites, and emulator tests cover `phone_gesture` continuous drags/multi-point paths/two-finger pinch with safe lift on abort, `phone_batch` 1–8 step sequence/parallel reads within the 10 MiB result cap, `compact: true` payloads, and `target` + `waitMs` control waiting.
- **Access Modes, Shared Shizuku Helper & Recent Fixes (`0.3.1-pre.3` – `0.4.0`)**: `Checks` run `50073518312` passes 7/7 jobs, covering Allowlist/Blocklist/YOLO switches, live permission refresh after returning from system settings, and API 35 stale notification timeout cancellation across API 35, 36, and 36.1, plus shared Shizuku helper reuse with 15 s idle exit, unbind cleanup, and post-swipe Shizuku keypad verification fallback on API 35.
