[中文](DEPLOYMENT.md) | **English**

# Deployment and Usage Guide

Steps to start the Bridge service, install and pair the Android APK, and connect AI Agent clients (such as Claude Desktop or custom MCP harnesses).

---

## Overall Topology

```text
[ AI Agent / Harness ]
         │ (MCP protocol: Streamable HTTP or stdio)
         ▼
[ Bridge Service ] (computer or server; container or standalone executable)
         ▲
         │ (Secure WebSocket: HTTPS/WSS, phone connects outbound)
[ Android Phone (APK) ] (Android 11+, Accessibility Service + Foreground Service)
```

- **Bridge**: Issues one-time pairing codes, stores hashed device identities, and exposes phone capabilities over standard MCP interfaces.
- **Android APK**: Establishes an outbound WebSocket connection to the Bridge, executes authorized requests from the Agent, and enforces local permission filters and instant pauses.

---

## Step 1: Run the Bridge Service

You can run the Bridge via Docker Compose, a standalone executable, or directly from source. All three share the same `pair`, `status`, `revoke`, and `mcp` subcommands, and store configuration and device identity outside the runtime so upgrades preserve them.

### Option 1: Docker Compose

Install Docker Engine and the Compose plugin, clone this repository, and copy the template configuration:

```sh
cp .env.example .env
```

Update `BRIDGE_PUBLIC_URL` in `.env` to an HTTPS URL reachable from your phone (for example, `https://phone-bridge.example.com`) and configure a TLS reverse proxy as shown below. Then run:

```sh
docker compose up -d --build
docker compose ps
docker compose exec bridge node /app/dist/cli.js pair
```

The image bundles Node.js and dependencies, so Node.js is not required on the host. Compose builds from source by default; to use a prebuilt multi-arch GHCR image, set `PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:<version>` in `.env` (`:latest` or `0.4.0` for stable releases, or an exact prerelease tag), then run `docker compose pull && docker compose up -d --no-build`. For offline deployments, download `phone-bridge-container.tar` from Releases and load it via `docker load -i phone-bridge-container.tar`.

By default, Compose publishes only on host loopback `127.0.0.1:8787` for an external HTTPS reverse proxy. Inside the container the service listens on `0.0.0.0:8787`, with `behindProxy: true` explicitly allowing internal plaintext proxying while the phone continues using HTTPS/WSS. The container does not terminate TLS itself. If your reverse proxy also runs in Docker, attach it to the same Docker network, forward to `bridge:8787`, and preserve original `Host` and WebSocket upgrade headers.

First startup generates a random `harnessToken` and persists `/data/bridge.config.json` and `/data/bridge-state.json` in the named volume `bridge-data` under a non-root user. Rebuilding or upgrading the container preserves existing credentials. Service settings in `.env` apply only during initial creation; edit the config file in the volume and restart for later changes. Back up the `bridge-data` volume when migrating, and keep it out of Git and container images. `docker compose down` preserves the volume; `docker compose down -v` deletes it.

Management commands also run inside the container:

```sh
docker compose exec bridge node /app/dist/cli.js status
docker compose exec bridge node /app/dist/cli.js pair --qr
```

For Streamable HTTP MCP, read `harnessToken` from the volume config on the protected host as the Bearer token for `/mcp`. For local stdio-only harnesses, use `docker compose exec -T bridge node /app/dist/cli.js mcp` (`-T` prevents terminal control codes from corrupting stdio).

For trusted LAN development only, set `BRIDGE_PUBLIC_URL=http://<LAN_IP>:8787`, `BRIDGE_BIND_ADDRESS=<LAN_IP>`, and `BRIDGE_ALLOW_INSECURE_LAN=true` before initial startup, and explicitly enable local HTTP on the phone. Do not use container-internal IPs, `0.0.0.0`, or `127.0.0.1` as `BRIDGE_PUBLIC_URL`.

### Option 2: Standalone Executable

If your selected [Release](https://github.com/hsd221/android-phone-bridge/releases) includes `phone-bridge-<version>-linux-x64`, `linux-arm64`, or `windows-x64.exe`, download the matching binary and verify its SHA-256 digest shown on the release page via `sha256sum <filename>` on Linux or `Get-FileHash -Algorithm SHA256 <filename>` on Windows. Standalone binaries embed Node.js and require glibc on Linux or Windows 11 on Windows.

Place the binary in a dedicated directory. On Linux, run `chmod +x <filename>` and optionally rename to `phone-bridge`:

```sh
./phone-bridge init --config bridge.config.json --public-url https://phone-bridge.example.com
./phone-bridge serve --config bridge.config.json
# Generate a QR code in another terminal
./phone-bridge pair --config bridge.config.json
```

On Windows PowerShell use `.\phone-bridge.exe` with the same flags. The service binds `127.0.0.1:8787` by default and requires an HTTPS reverse proxy as described below. Relative `stateFile` and `tls` paths resolve relative to the config file's directory, so upgrades only replace the binary while preserving data files. `--version` prints the binary version; `PHONE_BRIDGE_CONFIG` overrides the default config path.

### Option 3: Run from Source

#### Prerequisites
- **Node.js**: 22.0.0 or later.
- **OS**: Ubuntu Linux (24.04+ recommended) or Windows 11.

#### Build & Initialize
Clone the repository, install dependencies, and build:

```sh
npm ci
npm run build
```

Generate an initial configuration file:

```sh
node dist/cli.js init --config bridge.config.json
```

> **Note**: `init` creates a high-entropy random `harnessToken` in `bridge.config.json` without overwriting existing config files.

#### Start the Service
Keep the Bridge server running in a terminal or background service:

```sh
node dist/cli.js serve --config bridge.config.json
```

By default it listens on `127.0.0.1:8787`.

### File transfers and image size

Use a dedicated, existing folder for `transferDir`. A relative value resolves from the directory containing `bridge.config.json`. Keep credentials, device state, deployment files and executable search paths outside this folder. In Docker, use a persistent directory writable by the container user. The Bridge needs hard link support to publish files without overwriting them.

These optional fields can be added to the existing configuration. Restart the Bridge after editing it.

```json
{
  "transferDir": "shared-files",
  "maxFileBytes": 67108864,
  "defaultImageBytes": 2097152
}
```

- Omitting `transferDir` disables Bridge directory listings and file transfers. On the phone, select a writable folder in **Access → File transfers** and enable the individual tools. Use **Stop sharing this folder** to revoke access.
- `maxFileBytes` caps each file transfer in bytes (default 64 MiB). A call may lower it with `maxBytes`. Transfers share the usual `requestTimeoutMs` deadline (default 30 s, maximum 60 s).
- `defaultImageBytes` sets a default for images in `phone_media_read` and for screenshots, including batch calls. A per-call `maxBytes` takes precedence. Without this setting the defaults remain 1 MiB for media and 6 MiB for screenshots. Inline content accepts 1 byte through 8 MiB. Use a [file transfer](PROTOCOL-EN.md#file-and-image-transfers) for larger originals.
- Update both ends before using the new tools, thumbnail options or custom screenshot limits. Existing pairing data and configuration remain valid.

### Generate QR or Text Pairing Code
In a second terminal, generate a single-use pairing code:

```sh
node dist/cli.js pair --config bridge.config.json
```

An interactive TTY renders a black-and-white ANSI QR code, the Bridge URL, and a 16-character uppercase hex pairing code (64 bits of entropy).

- Pairing codes **expire after 5 minutes** and are **single-use**.
- Generating a new code immediately invalidates any prior unused code.
- Redirected stdout suppresses the QR code by default; `--qr` forces it, `--no-qr` omits it, and `--json` outputs machine-readable JSON. Because QR codes carry a temporary pairing credential, do not post screenshots or save them to shared logs.
- Ensure the full QR code and surrounding white quiet zone fit in your terminal window; widen the window or reduce font size if lines wrap, or enter the text code manually.
- `serve` omits pairing credentials so temporary codes do not enter service logs. If a device is already paired, `pair` returns a conflict error until the existing identity is revoked.

Check live Bridge connection status anytime via:

```sh
node dist/cli.js status --config bridge.config.json
```

---

## Step 2: Install and Configure the Android App

### 1. Obtain the APK
Download the APK from [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases) (`phone-bridge-<version>.apk`) and verify its SHA-256 digest on the release page, or build Debug/Release APKs from source:

**Build Requirements**:
- JDK 17
- Android SDK Platform 36 and Build Tools 35.0.0 (with `ANDROID_HOME` configured)

**Build Commands**:
```sh
cd android
./gradlew :app:assembleDebug :demo:assembleDebug
# On Windows PowerShell:
# .\gradlew.bat :app:assembleDebug :demo:assembleDebug
```

Outputs:
- Main app APK: `android/app/build/outputs/apk/debug/app-debug.apk`
- Standalone demo app APK: `android/demo/build/outputs/apk/debug/demo-debug.apk`

Release builds use `./gradlew :app:lintRelease :app:assembleRelease`. When `PHONE_BRIDGE_KEYSTORE` (absolute path), `PHONE_BRIDGE_STORE_PASSWORD`, `PHONE_BRIDGE_KEY_ALIAS`, and `PHONE_BRIDGE_KEY_PASSWORD` are supplied via environment variables, Gradle outputs `android/app/build/outputs/apk/release/app-release.apk`; without signing env vars it builds an unsigned release APK. Keep keystores and passwords out of version control. In-place upgrades require keeping the same signing certificate and incrementing `versionCode`. Release builds disable Android debuggable flags.

### 2. Install & Initial Pairing
1. Install the APK on an **Android 11 (API 30) or higher** device (no root required).
2. Open the **Connection** tab, tap **Scan to pair**, grant camera permission if prompted, and scan the terminal QR code. Confirm the server URL, tap **Fill pairing details**, and tap **Pair and connect** (or enter the URL and one-time code manually; declining camera permission does not affect manual pairing). Plain HTTP requires explicitly turning on **Allow local HTTP connection**.
3. Once paired, the app encrypts and saves its device token using Android Keystore. As long as network connectivity is available, it reconnects automatically in the background without re-pairing.

> **Note**: Do not enter `harnessToken` from `bridge.config.json` into the phone app; the phone uses its own one-time pairing code exchange for a separate device token.

QR scanning runs locally on-device without saving or uploading camera frames, Google Play services, or ML models, and releases the camera on exit. Scanning only fills the URL and code fields without changing tool or app permissions.

### 3. Permissions & Access Controls
All tool toggles and app permissions start **disabled by default** on a fresh install:

- **Core System Permissions** (check live status and open system settings from the **Settings** tab):
  - **Accessibility**: Required for reading UI trees, locating controls, tapping, swiping, and screenshots. Some custom ROMs require enabling "Allow restricted settings" in App Info first.
  - **Location**: Grant precise location and choose "Allow all the time" for background access if using `phone_location`.
  - **Foreground Notifications & Background Keep-Alive**: Allow notifications and exempt Phone Bridge from battery optimization / enable auto-start on vendor ROMs so the OS does not kill the persistent connection.
- **Per-App Access Control**:
  - Search by app name or package name under **Access → App permissions**. If `APP_DENIED` occurs when an input keyboard opens, search **Keyboard** or **Recently blocked** on that screen and grant read/operate as needed. You can also enable authorized non-root **Shizuku** in **Settings** to expand app discovery, or use **Add package** for hidden vendor packages.
  - **Allowlist** is the default mode. Supports multi-select and batch changes. **Enable all listed apps** turns on all tools and reading/operations for every app in the directory (including filtered-out items); unlisted and future newly installed apps remain denied by default.
  - **Blocklist** allows all apps except restricted ones. Select sensitive apps first, tap **Access mode → Blocklist**, optionally check restricting selected apps in the same confirmation dialog, and confirm. Individual apps can be restricted for reading and/or operations; allowing both removes an app from the blocklist.
  - **YOLO (allow all)** permits reading and operations for all external apps, including blocklisted items. Switching back to Allowlist or Blocklist restores their saved configurations.
  - **Risk Notice**: Blocklist and YOLO also cover hidden and newly installed apps, which can expose banking, messaging, and notification content. Switching modes preserves tool toggles, system grants, standalone unlock authorization, and pause states. Phone Bridge's own UI and unverified windows remain blocked.

#### Optional: Local Lock-Screen Unlock
1. Under **Access → Local unlock settings**, choose the PIN, password, or pattern matching your system lock screen and tap **Save on this phone** (pattern points are tapped in order, and Android adds crossed midpoints automatically). This leaves Android's actual lock screen unchanged.
2. Enable **Allow remote unlock requests**, the `phone_unlock` tool toggle, and the Accessibility Service. **Enable all listed apps** and **Enable all tools** leave unlock authorization disabled; saving or updating credentials preserves the current authorization switch.
3. The Agent checks `phone_status.screen` and calls `phone_unlock` with empty `{}`. **Do not pass lock-screen credentials in chat, MCP arguments, or Bridge config.** Credentials stay encrypted in Android Keystore locally, excluded from protocol fields, logs, and cloud backups.
4. Devices without a secure lock or under a trusted unlock state can leave credentials unset and let Android dismiss the keyguard. When credentials are saved, Phone Bridge wakes the screen and inspects the system lock screen—performing at most one bounded swipe-up inside a verified wallpaper-state keyguard window if no input keyboard is visible yet (skipping the swipe if a keyboard is visible or an overlay intersects). Back key or **Cancel this unlock** cancels the attempt. Biometric prompts and unrecognized lock screens are left for manual user handling.
5. If an input attempt is unconfirmed, canceled, or disconnected, Phone Bridge persistently blocks subsequent automatic inputs until the user unlocks manually, checks settings, and taps **Check and allow another attempt** (do not configure the Agent to retry automatically). First unlock after device reboot must be completed manually.

After unlocking, UI reading, screenshots, and actions still follow their tool and app grants; lock-screen content is not exposed remotely. Deleting local credentials or unpairing disables unlock authorization.

When non-root Shizuku is enabled and authorized under **Settings**, local unlock prefers the on-device shell service and falls back to Accessibility only if unavailable prior to starting credential entry. Once credential entry begins, disconnection halts immediately and locks retries rather than replaying across paths. Accessibility remains required to wake and reveal the verification screen.

For numeric PINs, Phone Bridge checks for a verified `key_enter` button first and otherwise checks a strictly verified MIUI auto-confirm layout (requiring protected `pinEntry`, all 10 uniquely labeled `key0`–`key9` digits, and verified empty-state controls `back_button` or `cancel_button` without an active `delete_button`). Call `phone_status` with `{"compact":false}` and inspect `unlock.lastAttempt` for failures (fixed enum fields only; cleared on process restart, disabling unlock authorization, or unpairing).

### 4. On-Device Control Protections
- **Instant Two-Tier Pause**: Toggle **Pause operations** or **Pause all access** from **Access** or directly from the persistent notification bar to immediately reject corresponding remote calls.
- **Sensitive Window Guards**: The app enforces `FLAG_SECURE` and hard-blocks remote inspection/control of its own package. Password fields, lock screens, and unauthorized system overlays abort perception and action calls.

---

## Step 3: Connect AI Agent / Harness

### Option 1: Streamable HTTP (Recommended)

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

Replace `<harnessToken>` with the token from `bridge.config.json`.

### Option 2: Local stdio Mode
For clients that only launch local MCP subprocesses (such as Claude Desktop):

```json
{
  "mcpServers": {
    "phone": {
      "command": "node",
      "args": [
        "/absolute/path/to/android-phone-bridge/dist/cli.js",
        "mcp",
        "--config",
        "/absolute/path/to/bridge.config.json"
      ]
    }
  }
}
```

- Use absolute paths such as `C:/Users/YourName/android-phone-bridge/dist/cli.js` on Windows. With a standalone binary, set `command` to `/absolute/path/to/phone-bridge` and `args` to `["mcp", "--config", "/absolute/path/to/bridge.config.json"]`.
- `stdio` acts as a lightweight local adapter; the underlying `serve` process must already be running.

### Upgrading & Version Checks

After updating source code, run `npm ci && npm run build` and restart the persistent `serve` process (restarting only a `stdio` client process does not update a running `serve` daemon). Under systemd, run `sudo systemctl restart phone-bridge`. Restarts abort in-flight requests; observe the phone before retrying any unknown action.

Call `phone_status` with `{"compact":false}` and inspect `bridge`, or run `node dist/cli.js status` to check the running `version`, `protocol`, and `supportedTools`. Server info remains available even while the phone is offline; once online, inspect `appVersion` and `tools` together. After upgrading, newly introduced tools (`phone_key`, `phone_lock`, `phone_gesture`, `phone_media_read`) start disabled by default and must be turned on individually on the **Access** tab. `phone_media_read` also requires Android image/video permissions; background clipboard reading uses optional non-root Shizuku and returns explicit errors when denied.

When adopting `phone_gesture`, `phone_batch`, compact queries, or `target` matching, update the Android APK, persistent Bridge, and local `stdio` adapter together. Existing single-step calls keep working without re-pairing. Use the full status result to verify `bridge.supportedTools` includes `phone_batch` and the phone returns `batch.maxSteps`.

`TOOL_NOT_SUPPORTED_BY_BRIDGE` indicates the running Bridge daemon has not registered the requested tool yet (rebuild and restart `serve`). `BRIDGE_AUTH_FAILED` and `BRIDGE_ACCESS_DENIED` indicate authentication or Host/Origin policy rejection, distinct from network reachability errors.

---

## Production Deployment & Reverse Proxy

Terminate TLS in front of the Bridge whenever the phone connects outside a trusted LAN.

### 1. Ubuntu: Caddy Reverse Proxy (Recommended)

**Example `bridge.config.json`**:
```json
{
  "host": "127.0.0.1",
  "port": 8787,
  "publicUrl": "https://phone-bridge.example.com",
  "harnessToken": "<random token generated by init>",
  "stateFile": "bridge-state.json",
  "requestTimeoutMs": 30000,
  "allowInsecureLan": false
}
```

**Minimal `Caddyfile`**:
```caddyfile
phone-bridge.example.com {
    reverse_proxy 127.0.0.1:8787
}
```
Caddy provisions and renews TLS certificates automatically and supports WebSocket upgrades out of the box.

### 2. Ubuntu systemd Service

Create `/etc/systemd/system/phone-bridge.service`:

```ini
[Unit]
Description=Android Phone Bridge Service
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=YOUR_USER
WorkingDirectory=/home/YOUR_USER/android-phone-bridge
ExecStart=/usr/bin/node /home/YOUR_USER/android-phone-bridge/dist/cli.js serve --config /home/YOUR_USER/android-phone-bridge/bridge.config.json
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
```

Replace `YOUR_USER` and the Node path (`command -v node`), then enable:
```sh
sudo systemctl daemon-reload
sudo systemctl enable --now phone-bridge
```

With the standalone binary, point `ExecStart` to `/path/to/phone-bridge serve --config /path/to/bridge.config.json`.

### 3. Windows 11 Deployment
1. Run `phone-bridge.exe serve --config bridge.config.json` (or `node.exe dist/cli.js serve --config bridge.config.json`) via Windows Task Scheduler at user logon with automatic restart on failure and working directory set to your install folder.
2. Pair with Caddy on Windows or an HTTPS tunnel, and keep Windows Firewall rules minimal.

### 4. Bridge Native TLS
You can also mount TLS certificates directly in `bridge.config.json`:

```json
{
  "host": "0.0.0.0",
  "port": 8787,
  "publicUrl": "https://phone-bridge.example.com:8787",
  "tls": {
    "certFile": "certs/fullchain.pem",
    "keyFile": "certs/privkey.pem"
  }
}
```
Certificates must match `publicUrl` and be trusted by Android's system CA store. Keep private keys out of version control.

---

## Local LAN Development Mode (Plaintext HTTP)

For trusted home/lab LAN testing without TLS:
1. Set `host` to `0.0.0.0` and `publicUrl` to your computer's LAN IP (e.g., `http://192.168.1.100:8787`).
2. Set `"allowInsecureLan": true` in `bridge.config.json`.
3. Turn on **Allow local HTTP connection** on the phone's **Connection** tab before pairing.

> **Note**: Plaintext HTTP/WS is unencrypted; use this mode only on trusted local networks.

---

## Tailscale Mode (`trustTailnet`)

For deployments where the Bridge and the harness only ever meet on a
[Tailscale](https://tailscale.com) tailnet — for example the Bridge
running in Termux on the phone itself, or on a tailnet-only host — the
harness may be unable to present the `harnessToken` (some credential
stores only release secrets to HTTPS origins, and Android Tailscale
cannot serve a publicly trusted certificate for the phone's MagicDNS
name). Setting `"trustTailnet": true` with an explicit peer allowlist
lets those WireGuard-authenticated peers replace the bearer token **for
tool calls only** (`/api/call` and `/mcp`). The allowlist, not tailnet
range membership, is the trust boundary: `100.64.0.0/10` also covers
carrier CGNAT and other VPNs, and a local app dialing the Bridge host's
own tailnet address routes via loopback with that address as its source.
Tailscale ACLs cannot see that traffic.

**List only remote harness IPs. Never add any of the Bridge host's own
addresses.** Each entry must be a single tailnet IP. CIDR ranges, IPv4
octets with leading zeros and IPv6 zone IDs such as `%tun0` are rejected.
Compressed and expanded IPv6 addresses match equally. The Bridge excludes
addresses reported by the OS and literal IPs in `host` and `publicUrl`.
Termux on an unrooted Android device may miss the Tailscale VPN interface.
The Bridge does not resolve hostnames to discover additional local IPs.
If the OS denies access to the interface list, even listed peers need the token.
If you cannot verify the peer addresses, leave `trustTailnet` off and use
the token.

1. Set `host` to `0.0.0.0`, `publicUrl` to the Bridge's tailnet address
   (e.g., `http://100.x.y.z:8787`), `"allowInsecureLan": true`,
   `"trustTailnet": true`, and `"trustTailnetPeers": ["100.a.b.c"]` (the
   harness node's exact tailnet address) in `bridge.config.json` — or
   pass `--allow-insecure-lan --trust-tailnet --trust-tailnet-peer
   100.a.b.c` to `init` (the peer flag is repeatable; `--allow-insecure-lan`
   is also required for the `http://100.x.y.z:8787` publicUrl). An empty
   allowlist with `trustTailnet` on is a config error. Turn on **Allow
   local HTTP connection** on the phone before pairing.
2. Restrict the port with a Tailscale ACL so only the harness node can
   reach it, e.g. allow `tcp:8787` from the harness node to the Bridge
   node and nothing else. This is defence in depth: the allowlist already
   decides who may call tools. Without the ACL, other tailnet devices can
   reach `/health` and consume the shared limit of 30 pairing attempts per
   minute on `/pair`. Mind subnet routers
   — traffic SNATed through one arrives with the router's tailnet
   address, so allowlist the router only if you mean to trust everything
   behind it.
3. Keep the phone's per-app/per-tool grants and pause controls as the
   second layer; they are unchanged by this option.

Boundaries that stay in force:

- Requests from sources that are neither loopback nor tailnet
  (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`) are refused with `403` on
  HTTP and WebSocket, so binding `0.0.0.0` does not expose the Bridge
  to the Wi-Fi LAN.
- Loopback and known local addresses still need the token for tool calls,
  even if listed.
- A tailnet-range source that is not allowlisted gets no trust either;
  it still needs the token for tool calls.
- `/admin/*` (pairing, revoke, status) always requires the
  `harnessToken`, even from the tailnet.
- Phone pairing and the device WebSocket still require the pairing code
  and device token respectively.
- `trustTailnet` cannot be combined with `behindProxy`: behind a proxy
  the source address would be the proxy's, not the caller's.

Transport encryption on the tailnet leg is WireGuard; the phone↔Bridge
leg is loopback when the Bridge runs on the phone, or WireGuard when it
runs on another tailnet host. Do not enable this mode on a shared
tailnet without the ACL in step 2, and keep the allowlist to the exact
harness node(s) — every listed peer can call tools within the phone's
app/tool grants.

---

## Operations & Credential Revocation

- **Protect credential files**: `bridge.config.json` contains `harnessToken` and `bridge-state.json` stores the hashed device identity; keep strict file permissions (`0600`).
- **Normal unpair**: Tap **Unpair** in the phone app to disconnect immediately and revoke the identity on the Bridge.
- **Emergency revoke**: If the phone is lost or offline, revoke from the Bridge host immediately:
  ```sh
  node dist/cli.js revoke --config bridge.config.json
  ```
  The old device token is invalidated immediately and a new pairing code is required to connect again.
