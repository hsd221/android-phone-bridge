<div align="center">

<img src="docs/assets/logo.svg" width="84" alt="Android Phone Bridge Logo" />

# Android Phone Bridge

**Let Claude Code, Cursor, or your own LLM see and control Android 11+ over Wi-Fi or 4G/5G — no root, no cloud relay, only the apps and tools you approve**

**English** | [简体中文](README.zh-CN.md)

[![Release](https://img.shields.io/github/v/release/hsd221/android-phone-bridge?style=flat-square&label=Release)](https://github.com/hsd221/android-phone-bridge/releases/latest)
[![npm](https://img.shields.io/npm/v/android-phone-bridge?style=flat-square&label=npm)](https://www.npmjs.com/package/android-phone-bridge)
[![CI](https://img.shields.io/github/actions/workflow/status/hsd221/android-phone-bridge/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/hsd221/android-phone-bridge/actions)
[![Android](https://img.shields.io/badge/Android-11%2B%20(API%2030%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/hsd221/android-phone-bridge/releases/latest)
[![License](https://img.shields.io/github/license/hsd221/android-phone-bridge?style=flat-square)](LICENSE)
[![Glama](https://glama.ai/mcp/servers/hsd221/android-phone-bridge/badges/score.svg)](https://glama.ai/mcp/servers/hsd221/android-phone-bridge)

[**Download APK**](https://github.com/hsd221/android-phone-bridge/releases/latest) · [**Quick Start**](#quick-start) · [Demo](#demo) · [Benchmarks](#benchmarks) · [Pairing & UI](#pairing--ui) · [Architecture](#architecture) · [MCP Tools](#mcp-tools) · [Documentation](#documentation)

</div>

---

## Demo

<div align="center">
  <img src="docs/assets/demo-workflow-en.gif" alt="Android Phone Bridge demo: 6-step sequential phone_batch, 3-way parallel cross-app read, and on-device allowlist and one-tap pause" width="780" />
  <p><sub>▲ Real emulator captures: 6-step <code>phone_batch</code> (sequence), 3-way <code>phone_batch</code> (parallel reads across notifications, media &amp; UI), plus on-device allowlist blocking &amp; one-tap pause</sub></p>
  <p><a href="https://youtu.be/FHZXrN0F3z4"><b>▶ Watch the full promo video on YouTube</b></a></p>
</div>

> [!TIP]
> The phone connects **outbound** to the Bridge over WebSocket—no inbound ports or NAT tunneling on the device. Aside from basic status checks, all apps and tools stay off until you approve them, and the notification shade lets you see what the AI is doing and pause operations or all access with one tap.

---

## Why Android Phone Bridge

With a desktop agent like Claude Code or Cursor, getting context from your phone usually means taking a screenshot, sending it over chat to your computer, and feeding the file back to the model. On the go, built-in phone assistants stay locked to vendor clouds and preset skills instead of your own workflows or local models.

With Android Phone Bridge running, you can simply tell your desktop agent to check your phone—it reads the UI tree, navigates, or grabs screenshots on its own. Your phone connects outbound over cellular or Wi-Fi to your self-hosted Bridge, so your reasoning can even stay on a local private LLM.

| | ADB-based MCP | Vision-only Agents | Built-in Phone AI | Android Phone Bridge |
| :--- | :--- | :--- | :--- | :--- |
| **Connectivity** | USB cable, same LAN, or extra tunneling | Often tied to local ADB or host relay | Vendor cloud only | **Outbound WSS over 4G/5G or Wi-Fi**—no open phone ports |
| **Token Cost & Speed** | Ad-hoc scripts or raw dumps | Full screenshot per step | Closed pipeline | **Accessibility tree + `compact` + 8-step `phone_batch`**; lowest time, tokens, and cost in the [75-task benchmark](#benchmarks) |
| **Privacy & Models** | Depends on wrapper scripts | Screenshots sent to cloud VLMs | Tied to vendor cloud and models | **Self-hosted & local-LLM friendly**; Bridge persists no screens or input |
| **Access Control** | Full device debug privileges once enabled | Minimal per-app isolation | Fixed by vendor | **Opt-in per-app & per-tool grants, Allowlist/Blocklist read-operate split, password field protection, live notification status & one-tap pause** |

### Benchmarks

Across **75 fully paired tasks** (AndroidWorld `seed=30`: 45 + AndroidLab: 30; 300 runs) comparing **Android Phone Bridge `v0.4.1`** against ADB, `mobile-mcp` `v1.0.23`, and `arc-mcp` `v1.14.0`:

- **Combined (75)**: **`71.2s`** time (lowest) · **`329,425`** tokens (lowest) · **`$0.3939`** cost (lowest) · `48.0%` (36/75) success *(vs. ADB 41.3%, `mobile-mcp` 50.7%, `arc-mcp` 52.0%)*
- **AndroidLab (30)**: **`56.7%`** (17/30, **#1**) success · `68.2s` time · **`265,132`** tokens
- **AndroidWorld (45)**: `42.2%` (19/45) success · **`71.3s`** time · **`347,804`** tokens

<div align="center">
  <img src="docs/assets/Benchmark-MCP-EN.png" alt="75-task paired benchmark comparing Android Phone Bridge v0.4.1, ADB, mobile-mcp v1.0.23, and arc-mcp v1.14.0" width="780" />
  <p><sub>▲ Setup: <code>deepseek-flash</code> / <code>dsh 0.3.0-rc.3</code>, max 30 steps / 420s, <code>arc-mcp</code> fair UI subset; DeepSeek off-peak pricing ($0.003 hit / $0.15 miss / $0.60 output per 1M tokens). Higher is better for success; lower otherwise.</sub></p>
</div>

---

## Quick Start

### 1. Start the Bridge and generate a pairing code

**Fastest trial via `npx` (Node.js 22+ — no clone, download, or Docker needed)**:

```sh
npx -y android-phone-bridge init --config bridge.config.json --public-url http://<LAN_IP>:8787 --host 0.0.0.0 --allow-insecure-lan
npx -y android-phone-bridge serve --config bridge.config.json
# In a second terminal
npx -y android-phone-bridge pair --config bridge.config.json
```

**Docker Compose (prebuilt GHCR image, always-on HTTPS deployment)**:

```sh
git clone https://github.com/hsd221/android-phone-bridge.git && cd android-phone-bridge
cp .env.example .env
# Edit .env: set BRIDGE_PUBLIC_URL to an HTTPS origin reachable from your phone,
# and set PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:latest
docker compose pull && docker compose up -d --no-build
docker compose exec bridge node /app/dist/cli.js pair
```

<details>
<summary>Other options: standalone executable (no Node.js/Docker) / local Docker build / source</summary>

- **Standalone executable** (no Docker, Node.js, or domain needed): Download `phone-bridge-<version>-linux-x64`, `linux-arm64`, or `windows-x64.exe` from [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases/latest) and verify it against the SHA-256 digest shown on the release page. On Linux, run `chmod +x` on the downloaded file first:
  ```sh
  ./phone-bridge init --config bridge.config.json --public-url http://<LAN_IP>:8787 --host 0.0.0.0 --allow-insecure-lan
  ./phone-bridge serve --config bridge.config.json
  # In a second terminal
  ./phone-bridge pair --config bridge.config.json
  ```
- **Local Docker source build**: After editing `BRIDGE_PUBLIC_URL` in `.env`, run `docker compose up -d --build`.
- **Node.js 22+ source** (`npm ci && npm run build`):
  ```sh
  node dist/cli.js init --config bridge.config.json --public-url https://phone-bridge.example.com
  node dist/cli.js serve --config bridge.config.json
  # Generate QR code and one-time pairing code in a second terminal
  node dist/cli.js pair --config bridge.config.json
  ```
- See the [Deployment Guide](docs/DEPLOYMENT-EN.md) for Caddy / native TLS reverse proxy setup, systemd, offline container archives, and LAN Docker configuration.

</details>

### 2. Install the APK and pair your phone

1. Download `phone-bridge-<version>.apk` from [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases/latest), verify the SHA-256 digest shown on the release page, and install on Android 11+.
   > **Upgrading from pre-v0.4.0?** Uninstall the old APK first due to the signing-key change (`v0.4.0` → `v0.4.1` updates in place).
2. On first launch or when the disclaimer is updated, read the notice and wait three seconds before tapping **Agree and continue**. If your build includes optional crash reporting (Google Firebase Crashlytics, off and uninitialized by default), choose whether to opt in—you can change this anytime in **Settings** (see [Privacy & Optional Crash Reporting](#privacy--optional-crash-reporting)). Then open the **Connection** tab to tap **Scan to pair**, or enter the Bridge URL and one-time code manually. If connecting over plain local Wi-Fi HTTP, turn on **Allow local HTTP connection** first.
3. Open **Settings** and **Access** to enable Accessibility, background exemptions, desired tool toggles, and target app permissions. Start with a single app like Calculator when testing.

> [!NOTE]
> On Android 13+ or vendor ROMs, sideloaded APKs often have Accessibility greyed out as *Restricted settings*. Open system **App info → ⋮ → Allow restricted settings** first, then return to enable Accessibility and disable battery restrictions.

### 3. Connect your MCP client

Read `harnessToken` from `bridge.config.json`. With Docker Compose, print it via `docker compose exec bridge cat /data/bridge.config.json`.

```json
{
  "mcpServers": {
    "phone": {
      "url": "https://phone-bridge.example.com/mcp",
      "headers": {
        "Authorization": "Bearer <harnessToken>"
      }
    }
  }
}
```

> Streamable HTTP works directly in clients such as Cursor, Claude Code, and VS Code; replace the URL with `http://<LAN_IP>:8787/mcp` for local Wi-Fi testing. Local `stdio`-only clients such as Claude Desktop can use `npx -y android-phone-bridge mcp --config ...`, `phone-bridge mcp --config ...`, `node /path/to/dist/cli.js mcp --config ...`, or `docker compose exec -T bridge node /app/dist/cli.js mcp`. See the [Deployment Guide](docs/DEPLOYMENT-EN.md).

---

## Pairing & UI

<table>
  <tr>
    <td width="52%" align="center">
      <img src="docs/assets/pair-terminal-qr.png" alt="Terminal pairing QR code output" width="100%" />
    </td>
    <td width="48%" valign="middle">
      <h3>Pair in a minute via terminal QR</h3>
      <ol>
        <li><b>Generate a code</b>: Run <code>pair</code> on your host or server to print a single-use 64-bit pairing code (valid for 5 minutes) and an ANSI QR code.</li>
        <li><b>Scan from the phone</b>: Open <b>Connection → Scan to pair</b> in the app, verify the Bridge URL, and confirm pairing (manual entry is also supported).</li>
        <li><b>Hardware-backed credentials</b>: The phone stores its long-lived token encrypted in Android Keystore (AES-GCM), while the Bridge stores only its SHA-256 hash.</li>
      </ol>
    </td>
  </tr>
</table>

<p align="center"><b>Native Kotlin UI (automatically follows system light / dark theme; supports English &amp; Simplified Chinese)</b></p>

<table align="center">
  <tr>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-connection-en-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-connection-en-light.png" />
        <img src="docs/assets/ui-connection-en-light.png" width="175" alt="Connection screen" />
      </picture>
      <br /><sub><b>Connection</b><br/>QR pairing &amp; status</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-access-en-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-access-en-light.png" />
        <img src="docs/assets/ui-access-en-light.png" width="175" alt="Access control screen" />
      </picture>
      <br /><sub><b>Access</b><br/>Two-tier pause &amp; tools</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-apps-en-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-apps-en-light.png" />
        <img src="docs/assets/ui-apps-en-light.png" width="175" alt="App permissions screen" />
      </picture>
      <br /><sub><b>App permissions</b><br/>Allowlist / Blocklist / YOLO</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-settings-en-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-settings-en-light.png" />
        <img src="docs/assets/ui-settings-en-light.png" width="175" alt="Settings screen" />
      </picture>
      <br /><sub><b>Settings</b><br/>System grants &amp; Live Updates</sub>
    </td>
  </tr>
</table>

---

## Architecture

```mermaid
flowchart LR
    Agent["AI Agent / Harness"] -- "MCP (Streamable HTTP / stdio)" --> Bridge["Bridge Service (Node.js 22+)"]
    Phone["Android App (Kotlin / API 30+)"] -- "Outbound WSS Connection" --> Bridge
    Phone --> Gate["Permission Gate & Security Guards"]
    Gate --> A11y["Accessibility Service / System APIs"]
    Gate -. "Optional non-root" .-> Shizuku["Shizuku (shell UID 2000)"]
```

- **Phone as eyes & hands only**: Planning and reasoning stay in the host Agent Harness; the mobile app stays lightweight and supports human-in-the-loop co-use.
- **Non-root baseline with optional Shizuku**: Core perception and input rely on Android Accessibility and standard permissions. Authorizing non-root **Shizuku (shell UID 2000)** enhances app launching, local unlock, coordinate/key input, and unlocked background clipboard reads—with **no generic shell tool exposed**.
- **Sensitive-window & anti-replay guards**: Blocks remote access to Phone Bridge's own UI, lock screens, and unauthorized windows (including IMEs); redacts password fields and blocks input into them; keeps screens, screenshots, location, and typed text off Bridge logs/disk; and does not replay side-effect operations after disconnects.

---

## MCP Tools

Exposes **23 MCP tools** covering device perception, UI interaction, file transfers, local lock/unlock, and multi-step batching:

- **Status & Sensing (10)**: `phone_status` · `phone_device_info` · `phone_apps` · `phone_ui` · `phone_screenshot` · `phone_notifications` · `phone_clipboard` · `phone_media` · `phone_media_read` · `phone_location`
- **Actions & Control (10)**: `phone_open_app` · `phone_tap` · `phone_swipe` · `phone_gesture` · `phone_input` · `phone_back` · `phone_key` · `phone_set_clipboard` · `phone_lock` · `phone_unlock`
- **Files (2)**: `phone_file_list` · `phone_file_transfer`
- **Batching (1)**: `phone_batch` (1–8 sequential steps or parallel distinct reads per request)

<details>
<summary>Expand all 23 tools and key capabilities</summary>

| Category | Tool | Capabilities |
| :--- | :--- | :--- |
| **Status & Sensing** | `phone_status` | Connection state, pause flags, screen/unlock state, tool grants, and Bridge version (Bridge info works even offline) |
| | `phone_device_info` | Model, Android version, security patch, battery, display dimensions/density, locale, and time zone |
| | `phone_apps` | Search launchable apps by label or package substring with pagination and compact output |
| | `phone_ui` | Read controls and selection states, filter with `query` or `actionableOnly`, and wait with `waitMs`. Use `collapseContainers: true` to omit plain wrappers or `textOnly: true` for labels |
| | `phone_screenshot` | Capture a PNG or optional JPEG thumbnail with `scaleX` / `scaleY`. Enable `retryOnUiChange` to retry once after a change in the same window |
| | `phone_notifications` | Read active notification titles and snippets from authorized apps |
| | `phone_clipboard` | Read clipboard text while unlocked (background reads supported via authorized non-root Shizuku) |
| | `phone_media` | List shared image/video metadata |
| | `phone_media_read` | Read a `phone_media` URI with a custom byte budget and optional thumbnails for oversized images |
| | `phone_location` | Read current coordinates and accuracy (background reads require "Allow all the time" location) |
| **Actions & Control** | `phone_open_app` | Launch an authorized app by package name |
| | `phone_tap` | Tap or long-press (50–2000 ms) by `nodeId`, unique exact `target`, or physical `x,y`. Short target taps can opt into `allowClickableParent` |
| | `phone_swipe` | Two-point swipe in physical screen coordinates |
| | `phone_gesture` | Separately authorized continuous drag (`holdMs`), multi-point path, and two-finger pinch/zoom (`secondPath`) |
| | `phone_input` | Set text on focused, `nodeId`, or `target` editable control (without auto-submit) |
| | `phone_back` | Trigger Android Back navigation |
| | `phone_key` | Separately authorized `HOME`, `BACK`, `ENTER`, or `TAB` key press |
| | `phone_set_clipboard` | Replace device clipboard text |
| | `phone_lock` | Separately authorized screen lock via Accessibility |
| | `phone_unlock` | Separately authorized zero-argument (`{}`) wake and unlock using credentials stored only on the phone |
| **Files** | `phone_file_list` | Page through a shared folder on either `side` |
| | `phone_file_transfer` | Copy in either direction with `direction`, `phonePath`, and `bridgePath`. Existing files are kept. |
| **Batching** | `phone_batch` | 1–8 steps in `sequence` (optional `delayMs` and `waitFor`, stop on first failure) or `parallel` reads. Excludes nesting, file tools, and lock/unlock |

- **Compact MCP results by default** for `phone_status`, `phone_apps`, `phone_notifications`, `phone_media`, and `phone_ui`, including batch steps. Pass `{"compact":false}` for full fields. Apps default to 50 per page. Use `nextOffset` to continue.
- **Wait for the UI to settle** with `phone_ui` or a `target` in `phone_tap` and `phone_input`. For example, `"waitMs": 3000, "waitForStableMs": 300` allows up to 3 seconds for 300 ms of stable layout and state.
- **Call status notifications**: Expandable notification shows target app/region and last 3 calls; optional Android 16+ Live Updates status chip.

</details>

### Files and images

In **Access → File transfers**, choose a dedicated folder and enable the file tools you need. Set `transferDir` to a separate directory in your Bridge config and restart the service. Each path is relative to its own shared folder. The destination directory must already exist. See [configuration](docs/DEPLOYMENT-EN.md#file-transfers-and-image-size) and [examples](docs/PROTOCOL-EN.md#file-and-image-transfers).

Set `maxBytes` per call. Add `"onOversize": "thumbnail"` to have the phone send a JPEG preview if an image exceeds your budget. Smaller images retain their original bytes.

---

## Documentation

> [!IMPORTANT]
> CI verifies the Bridge on Ubuntu and Windows, Docker smoke checks, and AOSP emulators (API 35 / 36 / 36.1). Background behavior and lock-screen layouts on vendor-customized ROMs should be validated on physical hardware following [TESTING-EN.md](docs/TESTING-EN.md).

| Document (English) | Chinese (zh-CN) | Scope |
| :--- | :--- | :--- |
| [Deployment & Usage (DEPLOYMENT-EN.md)](docs/DEPLOYMENT-EN.md) | [DEPLOYMENT.md](docs/DEPLOYMENT.md) | Docker, binaries, source builds, QR pairing, Caddy/systemd, credential revocation |
| [Protocol Specification (PROTOCOL-EN.md)](docs/PROTOCOL-EN.md) | [PROTOCOL.md](docs/PROTOCOL.md) | WebSocket handshake, 23 tool contracts, coordinate scaling, batching, error codes |
| [Implementation & Architecture (IMPLEMENTATION-EN.md)](docs/IMPLEMENTATION-EN.md) | [IMPLEMENTATION.md](docs/IMPLEMENTATION.md) | Module boundaries, outbound relay, credential isolation, multi-window checks, Shizuku & local unlock |
| [Android UI & Components (ANDROID-UI-EN.md)](docs/ANDROID-UI-EN.md) | [ANDROID-UI.md](docs/ANDROID-UI.md) | Tab layout, Allowlist/Blocklist/YOLO modes, call notifications, localization & app updates |
| [Testing & Verification (TESTING-EN.md)](docs/TESTING-EN.md) | [TESTING.md](docs/TESTING.md) | Automated checks, AOSP emulator E2E suites, CI matrix & 10-step real-device checklist |
| [Changelog (CHANGELOG.md)](CHANGELOG.md) | [CHANGELOG.zh-CN.md](CHANGELOG.zh-CN.md) | Release history and user-visible changes |
| [Contributing (CONTRIBUTING.md)](CONTRIBUTING.md) | [CONTRIBUTING.zh-CN.md](CONTRIBUTING.zh-CN.md) | Development setup, local checks, design boundaries & PR checklist |
| [Security Policy (SECURITY.md)](SECURITY.md) | [SECURITY.zh-CN.md](SECURITY.zh-CN.md) | Security invariants and private vulnerability reporting |

---

## Privacy & Optional Crash Reporting

Control traffic, screens, screenshots, clipboard, notifications, location, and input go only to your self-hosted Bridge—never through Firebase or any third-party cloud relay.

- **Sent to Google, not your Bridge**: Optional crash reporting uses **Google Firebase Crashlytics** (no Firebase Analytics or `AD_ID`) and sends crash/ANR and basic session reports (even without a crash) to Google. The app does not attach user content, Bridge URLs, or credentials, though unexpected crash error messages are sent as-is.
- **Off until you opt in**: `firebase_crashlytics_collection_enabled=false` is set and `FirebaseInitProvider` is removed, so Firebase stays off and uninitialized until you opt in (prompted on first launch; main process only). Toggle it anytime in **Settings**—turning it off stops further uploads and deletes unsent local reports (and skips initialization on the next launch), but does not delete reports already uploaded to Google.
- **Optional at build time**: Official Release builds include Crashlytics only when built with `google-services.json` (optional CI secret `GOOGLE_SERVICES_JSON_BASE64`). If you would rather not have Firebase on your phone at all, build from source without `google-services.json` (the repo default) or pass `-PdisableFirebase=true`—the build skips Firebase plugins and dependencies, excludes Firebase SDK code from the APK, and hides both the prompt and Settings toggle.

See [SECURITY.md](SECURITY.md) for the exact data fields, retention period, and privacy details.

---

## Disclaimer

This project (including the Bridge, Android client, documentation, and release artifacts) is provided “as is” solely as a connection tool. The developers do not host or control the Bridge or AI services you connect. After pairing, their requests can only read information and control your phone within the permissions you grant. AI may misunderstand instructions, send the wrong message, delete files by mistake, or take unintended actions, which can expose private information or cause data or financial loss.

Pair only with a Bridge you trust and grant only the minimum permissions you need. Use this project lawfully only on your own devices or devices you are authorized to access. Comply with applicable laws and the terms of service of the apps you control, and do not use it for unauthorized access, harassment, fraud, or other unlawful purposes. If anything looks wrong, you can pause all access at any time from the notification or the **Access** tab.

The developers do not guarantee uninterrupted, error-free operation or compatibility with all devices and apps. You are solely responsible for all direct and indirect consequences and losses resulting from downloading, installing, deploying, or using this project and any actions you authorize, including privacy leaks, data or financial loss, device issues, third-party restrictions, or account suspensions. To the maximum extent permitted by applicable law, the developers disclaim all warranties, express or implied, and accept no liability.

By using this project, you confirm that you have read, understood, and agree to these terms and responsibilities. If you do not agree, stop using it and remove or uninstall all related components.

---

<div align="center">

Licensed under [Apache License 2.0](LICENSE) · Featured as [Emerging in Awesome AI Agents](https://github.com/NipunaRanasinghe/awesome-ai-agents/blob/main/EMERGING.md) · [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · Star the repository if you find it useful

</div>
