<div align="center">

<img src="docs/assets/logo.svg" width="84" alt="Android Phone Bridge Logo" />

# Android Phone Bridge

**Self-hosted MCP (Model Context Protocol) bridge that exposes Android 11+ screen context and UI actions to external AI agents — without root**

**English** | [简体中文](README.zh-CN.md)

[![Release](https://img.shields.io/github/v/release/hsd221/android-phone-bridge?include_prereleases&style=flat-square&label=Release)](https://github.com/hsd221/android-phone-bridge/releases)
[![CI](https://img.shields.io/github/actions/workflow/status/hsd221/android-phone-bridge/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/hsd221/android-phone-bridge/actions)
[![Android](https://img.shields.io/badge/Android-11%2B%20(API%2030%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/hsd221/android-phone-bridge/releases)
[![Node.js](https://img.shields.io/badge/Node.js-22%2B-339933?style=flat-square&logo=nodedotjs&logoColor=white)](package.json)
[![License](https://img.shields.io/github/license/hsd221/android-phone-bridge?style=flat-square)](LICENSE)

[Demo](#demo) · [Pairing & UI](#pairing--ui) · [Architecture](#architecture) · [MCP Tools](#mcp-tools) · [Quick Start](#quick-start) · [Documentation](#documentation)

</div>

---

## Demo

> [!TIP]
> The phone connects **outbound** to the Bridge over WebSocket—no inbound ports or NAT tunneling on the device. All tools and apps start **denied by default**, with per-app grants and instant notification pauses.

<div align="center">
  <img src="docs/assets/demo-workflow.gif" alt="AI Agent controlling an Android phone via MCP" width="780" />
  <p><sub>▲ Live capture: AI Agent calls MCP tools over Streamable HTTP to open the demo app, read the UI tree, type text, tap confirm, scroll, and capture a screenshot</sub></p>
</div>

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
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-connection-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-connection-light.png" />
        <img src="docs/assets/ui-connection-light.png" width="175" alt="Connection screen" />
      </picture>
      <br /><sub><b>Connection</b><br/>QR pairing &amp; status</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-access-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-access-light.png" />
        <img src="docs/assets/ui-access-light.png" width="175" alt="Access control screen" />
      </picture>
      <br /><sub><b>Access</b><br/>Two-tier pause &amp; tools</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-apps-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-apps-light.png" />
        <img src="docs/assets/ui-apps-light.png" width="175" alt="App permissions screen" />
      </picture>
      <br /><sub><b>App permissions</b><br/>Allowlist / Blocklist / YOLO</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-settings-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-settings-light.png" />
        <img src="docs/assets/ui-settings-light.png" width="175" alt="Settings screen" />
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
- **Sensitive-window & anti-replay guards**: Blocks remote access to Phone Bridge's own UI, lock screens, password keyboards, and unauthorized windows; keeps screens, screenshots, location, and typed text off Bridge logs/disk; and does not replay side-effect operations after disconnects.

---

## MCP Tools

Exposes **21 MCP tools** covering device perception, UI interaction, local lock/unlock, and multi-step batching:

- **Status & Sensing (10)**: `phone_status` · `phone_device_info` · `phone_apps` · `phone_ui` · `phone_screenshot` · `phone_notifications` · `phone_clipboard` · `phone_media` · `phone_media_read` · `phone_location`
- **Actions & Control (10)**: `phone_open_app` · `phone_tap` · `phone_swipe` · `phone_gesture` · `phone_input` · `phone_back` · `phone_key` · `phone_set_clipboard` · `phone_lock` · `phone_unlock`
- **Batching (1)**: `phone_batch` (1–8 sequential steps or parallel distinct reads per request)

<details>
<summary>Expand all 21 tools and key capabilities</summary>

| Category | Tool | Capabilities |
| :--- | :--- | :--- |
| **Status & Sensing** | `phone_status` | Connection state, pause flags, screen/unlock state, tool grants, and Bridge version (Bridge info works even offline) |
| | `phone_device_info` | Model, Android version, security patch, battery, display dimensions/density, locale, and time zone |
| | `phone_apps` | Search launchable apps by label or package substring with pagination and compact output |
| | `phone_ui` | Read visible accessibility node hierarchy with `query`, `actionableOnly`, and `waitMs` |
| | `phone_screenshot` | Capture screen PNG with `scaleX` / `scaleY` ratios for physical coordinate mapping |
| | `phone_notifications` | Read active notification titles and snippets from authorized apps |
| | `phone_clipboard` | Read clipboard text while unlocked (background reads supported via authorized non-root Shizuku) |
| | `phone_media` | List shared image/video metadata |
| | `phone_media_read` | Bounded binary/image read from a `phone_media` URI (1 MiB default, 4 MiB max) |
| | `phone_location` | Read current coordinates and accuracy (requires "Allow all the time" background location) |
| **Actions & Control** | `phone_open_app` | Launch an authorized app by package name |
| | `phone_tap` | Tap or long-press (50–2000 ms) by `nodeId`, unique exact `target`, or physical `x,y` |
| | `phone_swipe` | Two-point swipe in physical screen coordinates |
| | `phone_gesture` | Separately authorized continuous drag (`holdMs`), multi-point path, and two-finger pinch/zoom (`secondPath`) |
| | `phone_input` | Set text on focused, `nodeId`, or `target` editable control (without auto-submit) |
| | `phone_back` | Trigger Android Back navigation |
| | `phone_key` | Separately authorized `HOME`, `BACK`, `ENTER`, or `TAB` key press |
| | `phone_set_clipboard` | Replace device clipboard text |
| | `phone_lock` | Separately authorized screen lock via Accessibility |
| | `phone_unlock` | Separately authorized zero-argument (`{}`) wake and unlock using credentials stored only on the phone |
| **Batching** | `phone_batch` | 1–8 steps in `sequence` (stop-on-error, optional `delayMs`) or `parallel` reads; no nesting or lock/unlock |

- **Compact responses (`compact: true`)**: Supported on `phone_status`, `phone_apps`, `phone_notifications`, `phone_media`, and `phone_ui`.
- **Target waiting**: `phone_tap` and `phone_input` accept `target` + `waitMs` to wait for a unique control to appear before acting.
- **Call status notifications**: Expandable notification shows target app/region and last 3 calls; optional Android 16+ Live Updates status chip.

</details>

---

## Quick Start

### 1. Start the Bridge and generate a pairing code (Docker Compose)

```sh
cp .env.example .env    # Set BRIDGE_PUBLIC_URL to an HTTPS origin reachable from your phone
docker compose up -d --build
docker compose exec bridge node /app/dist/cli.js pair
```

<details>
<summary>Other deployment options: GHCR image / standalone binary / Node.js 22+ source</summary>

- **Prebuilt GHCR multi-arch image**: Set `PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:<version>` in `.env`, then run `docker compose pull && docker compose up -d --no-build`.
- **Standalone executable** (from [Releases](https://github.com/hsd221/android-phone-bridge/releases)) or **Node.js 22+ source** (`npm ci && npm run build`):
  ```sh
  node dist/cli.js init --config bridge.config.json --public-url https://phone-bridge.example.com
  node dist/cli.js serve --config bridge.config.json
  # Generate QR code and one-time pairing code in a second terminal
  node dist/cli.js pair --config bridge.config.json
  ```
- See the [Deployment Guide](docs/DEPLOYMENT-EN.md) for Caddy / native TLS reverse proxy setup and LAN HTTP development mode.

</details>

### 2. Install the APK and pair your phone

1. Download `phone-bridge-<version>.apk` from [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases) (verify `SHA256SUMS`; requires Android 11+).
2. Open the **Connection** tab, tap **Scan to pair** (or enter the Bridge URL and one-time code manually; do not enter `harnessToken`).
3. Open **Settings** and **Access** to enable Accessibility, background exemptions, desired tool toggles, and target app permissions.

### 3. Connect your MCP client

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

> Local `stdio` MCP clients can use `node /path/to/dist/cli.js mcp --config ...` or `docker compose exec -T bridge node /app/dist/cli.js mcp`; see [Deployment Guide](docs/DEPLOYMENT-EN.md).

---

## Documentation

> [!IMPORTANT]
> CI verifies the Bridge on Ubuntu and Windows, Docker smoke checks, and AOSP emulators (API 35 / 36 / 36.1). Background behavior and lock-screen layouts on vendor-customized ROMs should be validated on physical hardware following [TESTING-EN.md](docs/TESTING-EN.md).

| Document (English) | Chinese Default | Scope |
| :--- | :--- | :--- |
| [Deployment & Usage (DEPLOYMENT-EN.md)](docs/DEPLOYMENT-EN.md) | [DEPLOYMENT.md](docs/DEPLOYMENT.md) | Docker, binaries, source builds, QR pairing, Caddy/systemd, credential revocation |
| [Protocol Specification (PROTOCOL-EN.md)](docs/PROTOCOL-EN.md) | [PROTOCOL.md](docs/PROTOCOL.md) | WebSocket handshake, 21 tool contracts, coordinate scaling, batching, error codes |
| [Implementation & Architecture (IMPLEMENTATION-EN.md)](docs/IMPLEMENTATION-EN.md) | [IMPLEMENTATION.md](docs/IMPLEMENTATION.md) | Module boundaries, outbound relay, credential isolation, multi-window checks, Shizuku & local unlock |
| [Android UI & Components (ANDROID-UI-EN.md)](docs/ANDROID-UI-EN.md) | [ANDROID-UI.md](docs/ANDROID-UI.md) | Tab layout, Allowlist/Blocklist/YOLO modes, call notifications, localization & app updates |
| [Testing & Verification (TESTING-EN.md)](docs/TESTING-EN.md) | [TESTING.md](docs/TESTING.md) | Automated checks, AOSP emulator E2E suites, CI matrix & 10-step real-device checklist |

---

<div align="center">

Licensed under [Apache License 2.0](LICENSE) · Star the repository if you find it useful

</div>
