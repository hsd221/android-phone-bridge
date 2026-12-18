**English** | [简体中文](CHANGELOG.zh-CN.md)

# Changelog

All notable user-facing changes to Android Phone Bridge are documented in this file.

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
