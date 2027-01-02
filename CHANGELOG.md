**English** | [简体中文](CHANGELOG.zh-CN.md)

# Changelog

All notable user-facing changes to Android Phone Bridge are documented in this file.

## [0.4.2-pre.3] - 2027-01-02

### Added
- **Optional Firebase Crashlytics crash reporting (off by default)**: Builds with Firebase Crashlytics configured stay disabled and uninitialized until explicitly turned on via the symmetric prompt shown after the disclaimer on first launch or in **Settings**. Reports are sent to Google (not your self-hosted Bridge) and include crash/ANR stack traces, error types and messages (unexpected crash messages as-is), basic session events, device/OS info, app version, and random installation identifiers; Analytics and `AD_ID` are excluded, tool errors/screen content/credentials are not actively attached, and disabling stops uploads and clears unsent local reports without deleting reports already sent to Google (typically retained for 90 days). Source builds without `google-services.json` (or with `-PdisableFirebase=true`) compile a zero-dependency no-op backend.

### Changed
- **Dependency update**: Bumped `ws` from `8.23.0` to `8.23.4`.

### Fixed
- **ColorOS password bouncer unlock**: Recognized the ColorOS `pwd_input_layout` password bouncer with profile-paired container/entry checks and scoped password-node disambiguation (keeping AOSP `pinEntry`/`passwordEntry` duplicate nodes fail-closed). Added a Shizuku `revealBouncer` sequence (`collapsePanels` with `cmd statusbar collapse` fallback, settle, and display-metric swipe) with accessibility fallback, Shizuku key-event entry and confirmation under strict trust/obstruction checks (accessibility fails closed for ColorOS password entry), and a fixed `reveal` diagnostic field (`none`/`accessibility`/`shizuku`/`shizuku_failed`).

### Docs
- Expanded bilingual Firebase Crashlytics disclosure notes across the README, Security Policy, Android UI guide, and implementation docs (including Google as recipient, session/FID/service-data scope, withdrawal boundaries, retention periods, source-build opt-out, and network reachability notes in the Chinese README), and updated ColorOS unlock protocol/implementation documentation.

## [0.4.2-pre.2] - 2027-01-01

### Added
- **Opt-in `trustTailnet` peer allowlist mode for Tailscale-only deployments**: Configure `trustTailnet: true` with an explicit `trustTailnetPeers` list (or `phone-bridge init --trust-tailnet --trust-tailnet-peer <IP>`) so only allowlisted Tailscale peers may call `/api/call` and `/mcp` without the Bearer token.

### Changed
- **Tailnet access & address validation**: Reject non-loopback, non-tailnet sources with `403` on HTTP and WebSocket upgrades when `trustTailnet` is enabled (keeping `/admin/*` token-only and returning `401` for device credential failures); normalize IPv6 and IPv4-mapped IPv6 literals, reject CIDR ranges, leading-zero IPv4, and `%interface` zone IDs, exclude loopback and known local Bridge addresses even if listed, disallow combining `trustTailnet` with `behindProxy`, and fall back to requiring the token (with a warning) if local interface enumeration fails.

### Docs
- Added bilingual `trustTailnet` deployment guidance covering peer allowlists, Tailscale ACL defence-in-depth, and Termux/Android VPN interface caveats; replaced the README demo GIF with bilingual 3-act workflow showcase GIFs.

## [0.4.2-pre.1] - 2026-12-28

### Added
- **Startup-only update prompts, skip version, and bilingual Markdown release notes**: Check for updates once at app startup instead of repeating on resume (manual check and download remain available); add local **Skip this version** support; render matching Markdown release notes by app language in both the prompt and Settings (4-line preview with expand/collapse), bundling the CommonMark license notice.
- **Disclaimer prompt & delayed confirmation for risky modes**: Show a disclaimer on first launch or when its text changes with a 3-second delay before **Agree and continue** (with a persistent entry at the bottom of **Settings**); add a responsibility notice and 3-second delay when switching to **Blocklist** or **YOLO** (switching back to **Allowlist** stays immediate); defer update and post-pairing notification prompts until the disclaimer is accepted.
- **UI stability waits & selection states**: Expose `selected`, `checkable`, `checked`, and `partiallyChecked` (`partiallyChecked` on Android 16+) in `phone_ui`, and add optional `collapseContainers: true` to omit bare layout wrappers without counting them toward `maxNodes`; add `waitForStableMs` (1–4999 ms, strictly less than `waitMs`) to `phone_ui` and targeted `phone_tap` / `phone_input` to wait for stable bounds and state (returning `UI_UNSTABLE` if unmet on timeout).
- **Guarded sequential batch steps (`waitFor`)**: Sequential `phone_batch` steps can declare `waitFor` outside `args` to verify authorized UI conditions after `delayMs` and before dispatch, stopping early with prior results if unmet.
- **Opt-in clickable parent taps & transient screenshot retry**: Add `allowClickableParent: true` for exact short `phone_tap` calls (`durationMs` < 500) to tap the nearest enabled clickable parent within the same app and window; add `retryOnUiChange: true` on `phone_screenshot` to discard a transiently changed frame and recapture once after 600 ms within the same authorized windows.

### Changed
- **Compatibility**: Using the new UI wait, container collapse, clickable parent tap, screenshot retry, `waitFor` step guards, selection states, or structured accessibility reasons requires updating both Bridge and the Android app; existing configuration and pairing data remain compatible.

### Fixed
- **Disabled vs. disconnected accessibility services**: Report the system switch, live connection, and `accessibility.state` separately in Settings and `phone_status` (`compact: false`); stop in-flight calls on unbind; include optional `error.reason` in single and batch `ACCESSIBILITY_UNAVAILABLE` errors for compatible clients (enabled by default in MCP, or via `X-Phone-Bridge-Error-Reason: 1` for direct HTTP calls).
- **Shortened Live Update chips**: Shorten app-launch and screenshot status chips while keeping full call details in the expanded notification.
- **Pre-Android 16 compatibility**: Guard tri-state accessibility `checked` constants so only Android 16 and later access them.
- **Oversized JSON number rejection**: Reject oversized JSON numbers before converting bounded tool arguments on Android.

### Docs
- Streamlined bilingual README onboarding and added disclaimer sections, npm / `npx` quick start and badge, 75-task paired benchmark charts, promo video links, and the Awesome AI Agents badge; updated UI, implementation, protocol, and tool-hint guides.

## [0.4.1] - 2026-12-22

### Added
- **Shared-folder file transfer (2 new MCP tools, 23 total)**:
  - `phone_file_list`: Separately authorized paginated listing of a shared folder on either `phone` or `bridge` (`side`, optional relative `path`, `limit`, `offset`).
  - `phone_file_transfer`: Separately authorized non-overwriting copy in either direction (`phone_to_bridge` / `bridge_to_phone`) over chunked WebSocket frames; excluded from `phone_batch` and automatic retries.
- **Bridge config & Android folder picker**: Added optional `transferDir`, `maxFileBytes` (64 MiB default), and `defaultImageBytes` in Bridge config, plus **Access → File transfers** folder selection and revoke controls on Android.
- **Image size limits & phone-side thumbnails**: Added `maxBytes` (1 byte–8 MiB inline; defaults 1 MiB for `phone_media_read`, 6 MiB for `phone_screenshot`), `onOversize: "thumbnail"`, and `thumbnailMaxDimension` (1–2048 px, default 1024) on `phone_media_read` images, `phone_screenshot`, and `phone_to_bridge` transfers to return a JPEG preview within budget while keeping original files unchanged.
- **On-demand screen text (`textOnly`)**: Added `textOnly` to `phone_ui` (single reads and `phone_batch`) to return distinct visible labels with password redaction, timing, and truncation metadata without changing the phone protocol.

### Changed
- **Compact MCP defaults & focused discovery**: Defaulted frequent MCP read tools to compact payloads (pass `compact: false` for full direct responses, grants, versions, or UI fields), trimmed redundant tool discovery metadata, deferred image byte budgets to the running Bridge, and refined field descriptions to guide focused reads and valid arguments.
- **Bridge validator reuse**: Reused request and per-connection WebSocket receipt validators while keeping device-specific checks local to each socket.
- **Compatibility**: Using the new file tools, thumbnail options, or screenshot byte limits requires updating both Bridge and the Android app; existing configuration and pairing data remain compatible.

### Fixed
- **Concise MCP argument feedback**: Reported one-based argument corrections before dispatch without echoing regexes, supplied keys, or full batch tool dumps.
- **Tool input clarity & diagnostics**: Clarified tool inputs, reported action paths, media sizes, and UI truncation causes, and standardized byte units in the English media size error.

### Docs
- Added the Glama MCP server score badge to both READMEs and documented file transfer, image sizing, compact read defaults, and `textOnly`.

## [0.4.0] - 2026-12-19

### Added
- **QR pairing**: Terminal ANSI QR output in `pair` (`--qr`, `--no-qr`, `--json`) and local Camera2 + ZXing QR scanning in the **Connection** tab alongside manual code entry.
- **Container & binary distribution**: Non-root read-only Docker Compose setup, multi-arch `ghcr.io` container images, offline `phone-bridge-container.tar` archives, and Node.js 22 SEA standalone binaries for Linux x64/arm64 and Windows x64.
- **4 new MCP tools**:
  - `phone_lock`: Separately authorized screen lock via Accessibility `GLOBAL_ACTION_LOCK_SCREEN` without waking locked devices.
  - `phone_media_read`: Separately authorized bounded image/video reads from `phone_media` URIs, returning MCP image or embedded binary blocks.
  - `phone_gesture`: Separately authorized continuous drag (`holdMs`), multi-point paths, and two-finger pinch/zoom (`secondPath`).
  - `phone_batch`: Multi-step execution for 1–8 sequential steps or parallel distinct reads under a single deadline.
- **App access modes & hidden apps**: Added **Blocklist** and **YOLO** modes alongside **Allowlist**, manual package entry, optional Shizuku hidden app discovery, and `appMode` reporting in `phone_status`.
- **Compact queries & target waiting**: Added `compact: true` payloads, `phone_apps` search and pagination, `phone_ui` `actionableOnly` and `waitMs`, plus exact `target` and `waitMs` resolution on `phone_tap` and `phone_input`.

### Changed
- **Shared Shizuku helper**: Reused a single non-root Shizuku helper process across input, app launch, background clipboard reads, and catalog discovery with a 15-second idle exit, keeping local unlock isolated.
- **Tool call notifications**: Merged consecutive call updates into one notification retained for 5 seconds after completion, showing target app, screen region, up to 3 recent calls when expanded, and optional Android 16+ Live Updates.
- **Validation & UI scan**: Aligned UTF-16 length limits and non-blank `query`/`target` checks across Bridge and Android, and reused app grants within a UI scan.

### Fixed
- **Background clipboard**: Reported `CLIPBOARD_UNAVAILABLE` when background reads are denied or empty, and added optional non-root Shizuku background reads.
- **Shizuku cleanup & unlock verification**: Cleaned up Shizuku helper processes on unbind or cancellation, and allowed Shizuku to verify the unlock keypad if Accessibility misses controls after a swipe.
- **API 35 notification visibility**: Canceled stale summary timeouts before updating an active tool call notification.

### Docs & Licensing
- Added [Apache License 2.0](LICENSE), visual bilingual READMEs, full English docs under `docs/*-EN.md`, contributor guides, security policy, and GitHub issue/PR templates.

## [0.3.0] - 2026-11-04

### Added
- `phone_key` for `HOME`, `BACK`, `ENTER`, and `TAB` with separate authorization and full visible-window checks.
- `durationMs` on `phone_tap` for node and coordinate long-presses.
- `scaleX` and `scaleY` in `phone_screenshot` for physical coordinate mapping.
- `bridge` version, protocol, and `supportedTools` in `phone_status`, including offline Bridge introspection.
- Distinct `TOOL_NOT_SUPPORTED_BY_BRIDGE`, `BRIDGE_AUTH_FAILED`, `BRIDGE_ACCESS_DENIED`, and `BRIDGE_PROTOCOL_ERROR` error codes.
- Non-debuggable release APK builds with upgrade signing continuity.

### Fixed
- Preserved visible descendants inside `!isVisibleToUser` containers in `phone_ui` and exposed `longClickable`.
