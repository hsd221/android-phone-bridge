[中文](PROTOCOL.md) | **English**

# Phone Bridge Protocol Specification (Protocol v1)

Wire protocol between the Bridge service and the Android client: pairing handshake, WebSocket session lifecycle, message contracts, and MCP tool mapping.

---

## 1. Transport Baseline

1. **Transport Security**:
   - Production traffic must use TLS (HTTPS and WSS).
   - The Android client enforces standard system certificate chain validation and rejects arbitrary self-signed certificates.
   - Plaintext HTTP/WS is permitted only for local development when explicitly enabled on both the Bridge (`allowInsecureLan: true`) and the Android app.
2. **Connection Direction**:
   - The phone always acts as a client, opening an outbound persistent WebSocket connection to `/device` on the Bridge.

---

## 2. Authentication and Device Pairing

Pairing follows a **one-time code → long-lived device token → hashed server persistence** model. Only one phone is bound per Bridge instance; unpair or revoke before pairing a new device.

### 1. Generate Pairing Code (Bridge)
- **Endpoint**: `POST /admin/pair`
- **Auth**: `Authorization: Bearer <harnessToken>`
- **Rules**:
  - Issues a 16-character uppercase hexadecimal string (64 bits of entropy) valid for 5 minutes.
  - Generating a new code immediately invalidates any previous unused code.

### 2. QR Payload Format
CLI pairing QR codes carry UTF-8 JSON (versioned independently of WebSocket `protocol`):

```json
{
  "type": "phone-bridge-pair",
  "version": 1,
  "url": "https://phone-bridge.example.com",
  "code": "0123456789ABCDEF",
  "expiresAt": 1794430000000
}
```

`expiresAt` is a Unix timestamp in milliseconds (the snippet above illustrates the schema only). Payloads are capped at 4096 characters with no unknown keys. `url` must be an HTTP(S) origin with no credentials, path, query, or fragment; `code` is a 16-char uppercase hex string.

The Android scanner validates type, version, origin, expiry, and code format before prompting the user to confirm the URL and populate the pairing form. Scanning issues no network calls, carries no `harnessToken` or device tokens, and does not modify HTTP, tool, or app grants. Final `/pair` exchange requires an explicit user tap, with expiry and single-use enforced authoritatively by the Bridge.

### 3. Exchange Device Identity (Phone)
- **Endpoint**: `POST /pair`
- **Rate limit**: Up to 30 attempts per minute globally per Bridge instance.
- **Request JSON**:
  ```json
  {
    "code": "ONE_TIME_CODE",
    "deviceId": "00000000-0000-0000-0000-000000000000",
    "label": "My Pixel Phone"
  }
  ```
- **Success Response**:
  ```json
  {
    "protocol": 1,
    "deviceId": "00000000-0000-0000-0000-000000000000",
    "token": "256-bit-random-secret-token"
  }
  ```
- **Credential Storage**:
  - **Bridge**: Stores only the SHA-256 hash of `token` in `bridge-state.json` without writing plaintext tokens to disk.
  - **Phone**: Encrypts `token` with Android Keystore (AES-GCM) in private storage with `allowBackup="false"`.

---

## 3. WebSocket Session Lifecycle

Once paired, the phone connects to `/device`.

### 1. Handshake
The phone sends its Bearer token in the WebSocket upgrade header (do not pass it as a URL query parameter):
```http
Authorization: Bearer <phone-token>
```

After upgrade:
1. **Phone sends `hello`** (must arrive within 10 seconds or the Bridge closes the socket):
   ```json
   {
     "type": "hello",
     "protocol": 1,
     "deviceId": "00000000-0000-0000-0000-000000000000"
   }
   ```
2. **Bridge validates and replies `ready`**:
   ```json
   {
     "type": "ready",
     "protocol": 1,
     "deviceId": "00000000-0000-0000-0000-000000000000"
   }
   ```
   Only after receiving `ready` does the mobile UI show **Connected**.

### 2. Heartbeat & Reconnect
- Periodic WebSocket Ping/Pong checks detect dead links and terminate stale sockets.
- When the same device reconnects, the Bridge closes the previous socket and fails any in-flight requests on the old link.

### 3. Unpairing & Revocation
- **Online revocation**:
  - Phone-initiated: `DELETE /device/revoke` (authenticated with phone Bearer token).
  - Admin-initiated: `POST /admin/revoke` (authenticated with `harnessToken`).
  - Bridge deletes the stored hash immediately and closes any active socket.
- **Offline unpairing**:
  - Unpairing offline on the phone destroys the local encrypted identity immediately and blocks all remote calls.
  - The phone retains an encrypted pending-revocation record and calls `/device/revoke` once connectivity returns.
  - An administrator can unilaterally revoke from the Bridge anytime via `node dist/cli.js revoke`.

---

## 4. Request Dispatch & Tool Contracts

### 1. Request Envelope
```json
{
  "type": "request",
  "protocol": 1,
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "issuedAt": 1793140000000,
  "expiresAt": 1793140030000,
  "tool": "phone_tap",
  "args": {
    "packageName": "com.example.app",
    "x": 360,
    "y": 720
  }
}
```

- **Timestamps & timeout**: Unix timestamps in milliseconds. Default timeout is 30 seconds (max 60 seconds).
- The Bridge sends `acceptErrorReason: true` in the request envelope when the caller supports structured reasons. The phone only includes `error.reason` when this flag is present, keeping responses compatible with older Bridges that reject unknown error fields. Both HTTP and stdio MCP enable it automatically. Direct `/api/call` clients can opt in with the `X-Phone-Bridge-Error-Reason: 1` header. Older phones may omit the reason.
- **Scheduling semantics**:
  - **Serialized across requests**: At most 8 in-flight requests are queued on the phone. A `phone_batch` counts as one request and prevents interleaving. Write operations always serialize; only explicitly parallel read steps inside a single batch overlap.
  - **Deduplication & re-checks**: The phone retains recent request IDs to reject replays, and re-validates permissions, pause state, and `expiresAt` immediately before execution.
  - **UI snapshot lifetime**: `nodeId` values from `phone_ui` are bound to the active snapshot and become invalid on UI changes, actions, or reconnects.

### 2. Tool Reference & Coordinate System

The protocol currently exposes 23 tools (authoritative Zod schemas live in `bridge/src/protocol.ts`):

- `phone_status`: Reports connection status, Android version, pause flags, per-tool grants (`tools`, with legacy `capabilities` preserved), app permissions, and Shizuku availability. `appVersion` and `appVersionCode` identify the mobile APK; `screen` reports screen-on, keyguard, device-locked, and initial-unlock state; `unlock` exposes standalone authorization, whether local credentials exist, retry-block state, and fixed `lastAttempt` fields (omitting credentials, nodes, and screen text).
- `phone_device_info`: Returns model, Android version, security patch, battery level/charging state, display metrics, locale, and time zone.
- `phone_apps`: Lists launchable apps and versions (`includeSystem: true` includes system launchers). Supports case-insensitive `query` substring filtering on label or package name, `offset` (0–100000), `limit` (1–200, default 50 when paging/searching or `compact: true`), and `compact`. Returns `count`, `total`, and `nextOffset`. Excludes local-only catalog additions from **App permissions**.
- `phone_notifications`: Reads active notification titles and snippets (requires Notification Access and read authorization for the source app).
- `phone_clipboard`: Takes `{}` and requires an unlocked device and tool grant. When non-root Shizuku is enabled and authorized, tries the constrained shell UID 2000 service first, otherwise native Android APIs. Returns `available: true`, `hasText`, `text` (first item's existing text, up to 10,000 UTF-16 units), `label` (up to 200 units), `truncated`, `path` (`android` or `shizuku`), and `capturedAt`. Non-text items yield `hasText: false, text: null` without dereferencing URIs/Intents. When both paths return null, reports `CLIPBOARD_UNAVAILABLE` (Android does not distinguish empty from background access denial).
- `phone_set_clipboard`: Replaces clipboard text (requires tool and operation grant; Android may show a standard privacy toast).
- `phone_media`: Lists shared media metadata by `kind` (`images`, `videos`, or `all`, sorted newest first up to `limit`); requires matching Android media permissions and returns metadata only.
- `phone_media_read`: Takes `{uri, maxBytes?, onOversize?, thumbnailMaxDimension?}`. Accepts only canonical `phone_media` URIs: `content://media/external/images/media/<id>` or `content://media/external/video/media/<id>` (`id` is a positive signed 64-bit integer with no leading zeros, query, fragment, or custom provider). Requires its own tool grant and matching Android media permission. `maxBytes` is `1`–`8388608` (default `1048576`). By default oversized items fail without returning truncated data. MIME must match `image/*` or `video/*`. Returns `{uri, mimeType, name, sizeBytes, base64, capturedAt}`; MCP maps PNG/JPEG/WebP/GIF to MCP `image` blocks and other media to embedded binary resources, omitting Base64 from text metadata. Treated as a read request (`pausedOperations` does not block it; `pausedAll`, revocation, or cancellation aborts it).
- `phone_file_list` lists the phone or Bridge shared folder. Pass `side` (`phone` or `bridge`), optional directory `path`, `limit` (1–100, default 50) and `offset` (0–100000, default 0). Omit `path` for root. Read `entries` with `name`, `type` (`file` or `directory`), and nullable `sizeBytes`. Pass `nextOffset` for the next page until it is null.
- `phone_file_transfer` copies one file with `direction` (`phone_to_bridge` or `bridge_to_phone`), `phonePath`, and `bridgePath`. Optional `maxBytes` lowers the configured `maxFileBytes` cap (default 64 MiB). Returns both paths, direction, actual `sizeBytes`, lowercase hex `sha256` and `thumbnail`.
- `phone_unlock`: Takes `{}`. Wakes and attempts local unlock. Requires both the `phone_unlock` tool toggle and standalone local unlock authorization, and obeys both pause tiers. **Enable all tools** leaves this authorization disabled, and PIN/password/pattern are omitted from protocol fields. Returns `unlocked: true`, `path` (`already_unlocked`, `system`, `local_credential`, or `shizuku`), and `screen` state. Falls back to Accessibility only if Shizuku is unavailable before credential entry starts; does not replay or retry automatically on failure.
- `phone_lock`: Takes `{}` only and invokes Accessibility `GLOBAL_ACTION_LOCK_SCREEN` (default off; does not inherit legacy operation-group grants; obeys both pause tiers; requires operation authorization for foreground and all visible windows when unlocked). Returns `ACTION_UNAVAILABLE`, `ACTION_REJECTED`, or `ACCESSIBILITY_UNAVAILABLE` on failure, or `accepted: true, alreadyLocked, path` (`"accessibility"` or `"none"` when already locked without waking). Callers check `phone_status.screen` for actual lock state; do not replay on unknown outcome.
- `phone_location`: Reads device location (`latitude`, `longitude`, accuracy, timestamp).
- `phone_ui`: Traverses visible windows' accessibility hierarchy. Keeps visible descendants inside `!isVisibleToUser` parents, exposes `clickable` and `longClickable`, omits hidden leaves, respects node/visit caps, and validates app access on windows and controls.
- `phone_screenshot`: Captures a PNG or optional JPEG preview. Returns `base64`, image and display dimensions, `scaleX` and `scaleY` for the returned image.
  - By default, `UI_CHANGED` discards the frame and fails the call. For read-only previews, `retryOnUiChange: true` discards the first frame on a change within the same window, waits 600 ms, rechecks access, and retries once at most. The active app, window ID, visible windows and their owners must still match. Locking, revoked access, cancellation, system rejection or a second failure stops capture. No action or batch is replayed.
  - MCP returns one image block and omits Base64 from text metadata. The client decides whether to save the image to a file.
- `phone_open_app`: Launches an authorized app by package name.
- `phone_tap` accepts exactly one of `nodeId`, exact `target`, or physical `x,y`. Optional `durationMs` (50–2000 ms, default 50) sets how long to hold the coordinates. The system and app determine what counts as a long press. For nodes (including `target`), durations of 500 ms or more request `ACTION_LONG_CLICK`, shorter durations request `ACTION_CLICK`. Unsupported actions return `ACTION_UNAVAILABLE`.
- `phone_swipe`: Linear swipe between physical screen coordinates.
- `phone_gesture`: Requires `packageName` and `path` (2–16 `[x,y]` physical pixel points that move), optional `secondPath` (distinct start point), `holdMs` (`0`–`2000`, default `0`), and `durationMs` (`100`–`3000`, default `400`). Requires its own tool grant and Accessibility; checks foreground, visible windows, and bounds before starting and continuing; on interruption after `holdMs`, lifts active pointers in place. Do not replay when outcome is unknown.
- `phone_input`: Sets text on `nodeId`, `target`, or current focus without auto-submitting.
- `phone_back`: Triggers system Back on the expected foreground app.
- `phone_key`: Sends `HOME`, `BACK`, `ENTER`, or `TAB` with optional `packageName` foreground assertion. Checks operation authorization across all visible windows (always blocking lock screen and Phone Bridge UI) and requires Accessibility for window verification. Uses Shizuku when available, or Accessibility fallback (`GLOBAL_ACTION_HOME`/`BACK`, IME Enter, or forward focus traversal).
- `phone_batch`: Combines 1–8 steps into one Bridge-to-phone request (details below).

#### File and image transfers

Both file tools require an online phone and independent grants, even when listing the Bridge folder. Neither is available in a batch. Pausing actions stops transfers. Pausing all access also blocks listings. Configure [shared folders](DEPLOYMENT-EN.md#file-transfers-and-image-size) first. `phone_status.permissions.transferFolder` indicates that a folder has been selected.

Use relative paths with `/` under each shared folder. Include the filename at both ends. Parent directories must exist. Absolute paths, `.`, `..`, empty segments, backslashes, reserved Windows filenames and Bridge symlinks are rejected. The destination must be new. No folders are created automatically.

| Action | Tool | Arguments |
| --- | --- | --- |
| Browse phone files | `phone_file_list` | `{"side":"phone","path":"Pictures"}` |
| Copy a PDF to the phone | `phone_file_transfer` | `{"direction":"bridge_to_phone","bridgePath":"report.pdf","phonePath":"Inbox/report.pdf"}` |
| Copy a photo to the Bridge with a 512 KiB budget | `phone_file_transfer` | `{"direction":"phone_to_bridge","phonePath":"Pictures/camera.jpg","bridgePath":"photo.jpg","maxBytes":524288,"onOversize":"thumbnail","thumbnailMaxDimension":960}` |

For `phone_media_read` images and `phone_screenshot`, `maxBytes` overrides `defaultImageBytes`. Omit `maxBytes` to use the running Bridge's settings. The MCP catalog leaves that default unset. Without either option the defaults are 1 MiB and 6 MiB respectively. Inline results allow 1–8388608 bytes to leave room for Base64 and JSON within the 12 MiB WebSocket message budget. Batches still share the 10 MiB serialized result budget. For larger originals use file transfer.

These calls and phone-to-Bridge image transfers support `onOversize` (`error` by default). Choose `thumbnail` to let the phone encode a JPEG only when the original exceeds the budget. `thumbnailMaxDimension` limits the longest edge to 1–2048 pixels (default 1024). The phone preserves aspect ratio and may reduce quality and dimensions further. The result includes `thumbnail: true`, `mimeType: "image/jpeg"`, `width` and `height`. The requested filename stays unchanged. The phone never edits the original or returns a truncated file. Video and Bridge-to-phone transfers do not support thumbnails.

**Wire format.** A file transfer starts with a normal request over the paired WebSocket. The phone initiates each binary exchange with the 36 ASCII bytes of the request UUID and a big-endian uint32 sequence starting at zero. For uploads it appends up to 256 KiB of data and waits for the header as acknowledgement. For downloads it sends only the header and receives the same header plus data. An empty data block marks EOF. The phone sends the normal JSON result with size and digest. The Bridge verifies both before reporting success. After an uncertain outcome, inspect the destination before retrying.

### 3. Compact Results & Control Targeting

Update the Android app and running Bridge together before using `collapseContainers`, `waitForStableMs`, step-level `waitFor`, `allowClickableParent` or `retryOnUiChange`. Update the local stdio client too if you use it. Existing requests work without these fields under protocol version 1. Older components may reject unknown parameters with `INVALID_ARGUMENT`. Never remove a precondition to retry an action automatically.

The five tools below default to `compact: true` on MCP (HTTP and stdio), both standalone and in batches. When upgrading clients that rely on grants, versions, unlock diagnostics or full node fields, pass `{"compact":false}` explicitly, in the step's `args` for batches. Direct `/api/call` requests retain their original defaults (full standalone results and compact batch steps).

| Tool | Compact Response |
| :--- | :--- |
| `phone_status` | Connection state, pause flags, and `screen` (`connected: false` only when offline). Use `compact: false` for grants and `bridge` metadata. |
| `phone_apps` | Keeps `label`, `packageName`, and `enabled: false` (when disabled), omitting versions. Pages default to 50 apps. Pass `nextOffset` as `offset` until it is absent. |
| `phone_notifications` | Keeps source package, timestamp, title, and snippet. |
| `phone_media` | Omits bucket/collection fields; keeps `uri`, name, MIME, size, and added time. |
| `phone_ui` | Shorter snapshot IDs; omits package names matching root, empty labels, duplicate descriptions, and default booleans (`enabled` omitted = true, others omitted = false). `nodeId` works directly in tap/input. |

`phone_ui` matches `query` against text, description, or full view ID (case-insensitive substring). `actionableOnly: true` selects enabled clickable, long-clickable, editable, or scrollable controls. Any new UI read invalidates prior `nodeId`s.

Nodes include the accessibility flags `selected`, `checkable`, `checked`, and `partiallyChecked` (partial checks are available on Android 16+). Compact output omits false flags. Interpret the checked state only when `checkable` is true. Use a screenshot if the app indicates selection only through color or images and exposes no accessibility state.

Optional `collapseContainers: true` omits common layout wrappers without labels, resource IDs, interaction, or state. Leaf nodes remain visible and all descendants still undergo access checks. Omitted wrappers do not count toward `maxNodes`. By default all matching nodes are kept.

To read page text, pass `{"textOnly":true}` to `phone_ui` over MCP, including in a batch step. The result includes `packageName`, `capturedAt`, `truncated`, optional `truncationReasons` and a `texts` array of strings. Each node contributes its nonempty text and distinct description in traversal order. Identical labels on different nodes are preserved. Passwords appear as `[redacted]`.

MCP extracts the labels after the phone applies filtering, waiting and `maxNodes` in compact mode. A node matched only by view ID can have no labels. Omit `textOnly` to get node IDs, coordinates and control state. `textOnly: true` conflicts with `compact: false`. Direct `/api/call` requests do not accept `textOnly`.

Complete snapshots return `truncated: false`. Incomplete snapshots return `truncated: true` and a `truncationReasons` array with one or more of the following values. Older phones may return only the boolean.

| Reason | Meaning |
| --- | --- |
| `maxNodes` | The result limit was reached with nodes still queued. Increase `maxNodes` (up to 500) or filter with `query` or `actionableOnly`. |
| `traversalLimit` | Visited and queued nodes share a 2,000-node budget. Some children could not be queued. |
| `childLimit` | Only the first 500 children of a parent were checked. |
| `missingChild` | Android did not return a child node. |

Filtering happens after dequeue and only helps with `maxNodes`. When traversal is incomplete, an empty result does not establish that a control is absent.

For `phone_tap` and `phone_input`, a known `target` works without a prior UI read. It requires a `phone_ui` grant, the action's grant, and app read and operation permissions. The target must exactly match the text, description, or full view ID (case-sensitive) of one enabled, non-password control supporting the action in the expected foreground app. There is no fallback to coordinates or focus.

Some list rows put the label on a child and handle taps on a container. Use `{"packageName":"com.example.app","target":"Details","allowClickableParent":true}` for a short tap. The matching node takes priority if clickable. Otherwise the nearest clickable ancestor handles the tap. Every node along that path must be visible, enabled, in the same app and window, and outside password fields. Multiple eligible matches still return `AMBIGUOUS_TARGET`. The phone rechecks the label and path before dispatch. This option is off by default and requires `phone_tap` with `target` and a duration below 500 ms.

`query` and `target` allow 1–200 non-blank characters; `nodeId` allows 1–100; `text` in `phone_input` and `phone_set_clipboard` allows up to 10,000—all measured in **UTF-16 code units** (e.g., `"𠮷"` counts as 2) and validated on both Bridge and phone.

`waitMs` (`0`–`5000`, default `0`) polls the active UI read-only until a `query` match or exact `target` appears (ordinary `query` returns an empty list on no match, whereas timed-out waits or missing `target` return `UI_NOT_FOUND`).

Use `waitForStableMs` (1–4999) with `phone_ui` (with or without `query`) or a `target` in `phone_tap` and `phone_input` to require at least one match and a continuous stable interval. With this option, `waitMs` defaults to 5000 ms and must exceed `waitForStableMs`. It covers both finding and settling. For example, `{"query":"Save","waitMs":3000,"waitForStableMs":300}` waits up to 3 seconds for a match that is stable for 300 ms.

The phone polls read-only, uses the last snapshot, and dispatches the action once. Window or accessibility content changes, missing matches, and changes to matched labels, bounds, or state restart the interval. Stability reflects accessibility events and visible matches. Images may still load or change. Include a label unique to the intended page to avoid accepting a static loading screen.

### 4. Batch Calls (`phone_batch`)

`phone_batch` runs 1–8 steps in a single MCP call and WebSocket request. Each step takes `tool` and optional `args` (defaults to `{}`). Top-level `packageName` sets a default for steps that accept `packageName`, overridable per step. Reads supporting `compact` default to `compact: true` inside batches unless `compact: false` is passed explicitly.

Default `mode` is `sequence`:

```json
{
  "packageName": "com.example.app",
  "steps": [
    {"tool": "phone_open_app"},
    {"tool": "phone_input", "args": {"target": "com.example.app:id/search", "text": "example", "waitMs": 3000}},
    {"tool": "phone_tap", "args": {"target": "Search", "waitMs": 1500}},
    {"tool": "phone_ui", "args": {"query": "Results", "waitMs": 3000, "textOnly": true}}
  ]
}
```

This single MCP call launches an app, fills a field, taps Search and waits for the result label. Use `target` and `waitMs` for known unique controls. When the choice depends on the screen, inspect `phone_ui` first and use a fresh `nodeId` for the next action.

Set `waitFor` alongside `args` on a sequence step. This step waits for “Edit profile” to appear and remain stable for 300 ms before tapping “Save”.

```json
{
  "tool": "phone_tap",
  "waitFor": {"target": "Edit profile", "waitMs": 3000, "waitForStableMs": 300},
  "args": {"packageName": "com.example.app", "target": "Save"}
}
```

`waitFor` reads the UI after `delayMs` and before dispatch. It requires `phone_ui` and app read access. The step's `packageName` takes priority over the batch default. With neither, the check uses the active app. Use `target` for a unique exact, enabled, visible label or view ID, even if it cannot be clicked. Alternatively, use `query` for any substring match or only `waitForStableMs` for page stability. Password nodes never match. The default is one check. Supply `waitMs` to poll, with the same timeout rules as above for stability.

An unmet condition returns a step error with prior results and prevents that step and all subsequent steps from running. The check adds no step or node output. It invalidates old `nodeId` values for the current and following steps. A stable page can still have a different control at a fixed coordinate. Prefer `args.target` when possible.

- **Upfront & per-step validation**: Both Bridge and phone validate all step schemas before starting; the phone pre-checks tool and explicit package grants before step 1 and re-checks grants, pauses, connection, and remaining deadline at each step. No nested batches; `phone_lock` and `phone_unlock` cannot run inside batches. `nodeId` cannot be used after a UI read or operation step within the same batch (use `target` instead).
- **`sequence` mode**: Stops on the first error without rolling back completed steps; supports per-step `delayMs` (`0`–`5000`). All steps share the single request deadline.
- **`parallel` mode** allows distinct reads only. It excludes actions, `delayMs`, and `waitFor`. After preflight, one failing read does not discard other read results.
- **Binary & byte budgets**: At most one binary read (`phone_screenshot` or `phone_media_read`) per batch. Cumulative serialized UTF-8 result budget is 10 MiB (`RESULT_TOO_LARGE` if exceeded). MCP emits binary content blocks once and strips Base64 from text metadata.
- **Return format**: On success, `data.results` returns `{ok, data}` per step in input order. On runtime failure, top-level `ok` is `false` (MCP `isError: true`) with 1-based `error.step` and partial `error.results`; preflight/timeout/disconnect failures may omit `results`, and uncertain side effects set `outcomeUnknown: true` (do not auto-replay).

### 5. Execution Paths & Status Reporting

In full `phone_status`, `appMode` defines how `apps` entries are interpreted (`read` and `operate` are effective permissions per package):

| `appMode` | `apps` contents | Unlisted apps |
| :--- | :--- | :--- |
| `allowlist` (or omitted on legacy APKs) | Explicitly configured allowlist entries | Denied by default |
| `blocklist` | Restricted packages only | Reading and operations allowed |
| `yolo` | `{}` (both saved lists inactive) | Reading and operations allowed |

This mode governs windows, controls, notifications, and app launches uniformly; Phone Bridge's own UI and unverified windows stay blocked, and two-tier pauses, tool toggles, system permissions, and standalone unlock authorization still apply.

Coordinate taps/long-presses, swipes, focusless inputs, Back, and keys prefer the constrained ADB-equivalent channel (non-root Shizuku shell UID 2000), falling back to Accessibility only if unavailable before action dispatch. Node actions, multiline inputs that cannot be safely shell-encoded, and started/uncertain actions do not switch channels or replay. `phone_status.permissions` reports live availability for `adbInput`, `notificationAccess`, `mediaImages`, and `mediaVideos`.

Full `phone_status` includes `batch: { maxSteps, parallelReads }` and `bridge: { version, protocol, supportedTools }`. Offline queries still succeed with `connected: false` and `bridge`.

`unlock.lastAttempt` is `null` or an object with seven fixed fields: `stage` (`checking`, `waking`, `waiting_for_bouncer`, `waiting_for_keyguard`, `revealing`, `preflight`, `entering_credential`, `verifying`), `outcome` (`RUNNING`, `SUCCESS`, or error code), `systemDismiss` (`not_requested`, `wake_only`, `system`), `revealAttempted`, `credentialAttempted`, `reveal` (`none`, `accessibility`, `shizuku`, `shizuku_failed`, or `shizuku_failed_accessibility`), and `reason` (`none`, `unrecognized`, `container_unavailable`, `entry_unavailable`, `entry_not_protected`, `entry_not_editable`, `entry_not_focused`, `password_unmappable`, `entry_not_empty`, `entry_empty_state_unknown`, `digit_control_unavailable`, `confirm_control_unavailable`, `auto_confirm_unverified`, `password_action_unavailable`, `pattern_bounds_invalid`, `back_control_missing`, `back_control_hidden`, `back_control_disabled`, `back_control_ambiguous`, or `back_control_not_actionable`). Stored in memory only and cleared when unlock authorization is disabled or unpaired.

> **Coordinate Scaling Formula**:
> All touch and gesture coordinates use the main display's physical pixels (0-indexed within screen and target window bounds). `phone_screenshot` may downscale images and returns `displayWidth`, `displayHeight`, `width`, `height`, plus `scaleX = width / displayWidth` and `scaleY = height / displayHeight`:
> - `physicalX = round(imageX / scaleX)`
> - `physicalY = round(imageY / scaleY)`

#### Accessibility service

With the phone online, `phone_status({"compact":false})` reports the system switch in `accessibility.enabled` (`null` if unreadable), the live service connection in `accessibility.connected`, and the current state in `accessibility.state`. The existing `permissions.accessibility` boolean matches `accessibility.connected`. Top-level `connected` describes only the Bridge link. Older phones may omit the `accessibility` object.

| `accessibility.state` | Meaning and next step |
| --- | --- |
| `CONNECTED` | The service is connected. Tool permissions and pauses still apply. |
| `DISABLED` | Turn on the Phone Bridge accessibility service in system settings. |
| `ENABLED_BUT_DISCONNECTED` | The switch is on. Check again shortly. If the service stays disconnected, check for other automation tools or turn the service off and back on. |
| `SETTING_UNREADABLE` | The service is disconnected and the switch could not be read. Check Accessibility in system settings. |

When the service is unavailable, `error.code` remains `ACCESSIBILITY_UNAVAILABLE`. If the service was disconnected at the start, `error.reason` matches one of the three disconnected states above. A disconnect during a call returns `DISCONNECTED_DURING_OPERATION` for that call only. Actions that may have taken effect carry `outcomeUnknown: true`. A batch preserves the reason in the failed step and the top-level error. After reconnection, check the outcome and confirm whether to continue. Never replay the interrupted action automatically.

---

## 5. Responses, Cancellation & Error Codes

### 1. Result Envelope
**Success**:
```json
{
  "type": "result",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "result": {
    "ok": true,
    "data": {
      "accepted": true,
      "path": "accessibility"
    }
  }
}
```
> `accepted: true` confirms the system accepted the action. Use `phone_ui` or `phone_screenshot` to verify the app-level outcome when needed. For taps, swipes, input, back and keys, `path` identifies the execution channel (`accessibility` or `adb` for Shizuku input). Apps launched through Shizuku report `shizuku`.

**Failure**:
```json
{
  "type": "result",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "result": {
    "ok": false,
    "error": {
      "code": "APP_DENIED",
      "message": "Access to app com.example.app is not authorized"
    }
  }
}
```

### 2. Cancellation & Anti-Replay
Bridge sends explicit cancel frames on timeout or client abort:
```json
{
  "type": "cancel",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789"
}
```
- Pausing, changing permissions, unpairing, or disconnecting drops queued pending requests on the phone immediately.
- **Irreversible dispatches**: If an action was handed to Android before disconnect/timeout interrupted confirmation, `outcomeUnknown: true` is returned.
- **No replay**: Neither the Bridge nor the phone re-sends or replays prior state-changing actions upon reconnection.

### 3. Error Code Reference

| Code | Meaning |
| :--- | :--- |
| `PHONE_OFFLINE` | Phone is not currently connected to the Bridge. |
| `BRIDGE_UNAVAILABLE` | Internal Bridge failure or forwarding error. |
| `TOOL_NOT_SUPPORTED_BY_BRIDGE` | Running Bridge does not register this tool (rebuild and restart `serve`; maps legacy HTTP 400 `Unknown tool`). |
| `BRIDGE_AUTH_FAILED` | Bridge rejected Harness Bearer credentials (HTTP 401). |
| `BRIDGE_ACCESS_DENIED` | Bridge rejected `Host`, `Origin`, or access policy (HTTP 403). |
| `BRIDGE_ENDPOINT_NOT_FOUND` | Endpoint path not found (HTTP 404); verify URL and Bridge version. |
| `BRIDGE_PROTOCOL_ERROR` | Malformed tool result from Bridge/phone; do not replay if `outcomeUnknown: true`. |
| `INVALID_ARGUMENT` | Invalid input types, ranges or combinations. MCP preflight rejects the entire call before dispatch and identifies up to three fields. Step numbers in the message and `error.step` start at 1. |
| `ACTION_UNAVAILABLE` | Target node or focus does not support the requested action. |
| `TIMEOUT` | Request exceeded its deadline waiting for response. |
| `CANCELLED` | Canceled while queued or interrupted by user action/pause. |
| `EXPIRED` | Request arrived after `expiresAt`. |
| `REPLAY_REJECTED` | Duplicate request ID rejected. |
| `BUSY` | In-flight queue on phone is full (limit 8). |
| `PAUSED` | User enabled **Pause all access** on the phone. |
| `OPERATIONS_PAUSED` | User enabled **Pause operations** (read tools may still run). |
| `CAPABILITY_DENIED` | Requested tool toggle is disabled on the phone. |
| `APP_DENIED` | Target app, visible window, or control owner lacks authorization, or targets Phone Bridge itself. |
| `APP_CHANGED` | Expected foreground app changed at dispatch time. |
| `RESULT_TOO_LARGE` | Batch serialized result exceeded 10 MiB budget. |
| `UI_NOT_FOUND` | Exact `target` missing or `waitMs` timed out without a match. |
| `UI_UNSTABLE` | A match was present at timeout but did not stay stable for the requested interval. |
| `UI_CHANGED` | The UI changed during a read, capture or step condition check. Inspect the current page again. |
| `AMBIGUOUS_TARGET` | Multiple controls matched `target`; inspect `phone_ui` and use `nodeId`. |
| `UI_TRUNCATED` | Incomplete traversal prevented uniqueness verification. Inspect `phone_ui` and use a fresh `nodeId`. |
| `STALE_NODE` | `nodeId` is no longer valid because the UI snapshot changed. |
| `PERMISSION_REQUIRED` | Missing required Android runtime permission (e.g., location). |
| `BACKGROUND_LOCATION_REQUIRED` | Missing "Allow all the time" background location grant. |
| `CLIPBOARD_UNAVAILABLE` | Clipboard empty or OS denied background read; enable authorized Shizuku for background reads. |
| `MEDIA_PERMISSION_REQUIRED` | Missing or revoked Android image/video media permission. |
| `MEDIA_NOT_FOUND` | Media URI does not exist or was deleted. |
| `MEDIA_TYPE_UNSUPPORTED` | Invalid MIME type or collection mismatch (`images` vs `video`). |
| `MEDIA_TOO_LARGE` | The message gives the declared size and byte limit when metadata exceeds the limit. A streaming overflow reports only the limit. |
| `FILE_TRANSFER_DISABLED` | Configure a dedicated Bridge `transferDir`. |
| `FILE_FOLDER_REQUIRED` | Choose a writable folder on the phone or renew its grant. |
| `FILE_NOT_FOUND` / `FILE_EXISTS` | Check the source and parents or choose an unused destination. |
| `FILE_TOO_LARGE` / `SCREENSHOT_TOO_LARGE` | The file or screenshot exceeds the effective byte limit. |
| `THUMBNAIL_UNAVAILABLE` | Image decoding failed or a JPEG could not fit the requested limit. |
| `FILE_UNAVAILABLE` / `FILE_CLEANUP_FAILED` | Check folder access, storage space and temporary files. |
| `MEDIA_UNAVAILABLE` | Media provider or stream temporarily unreadable. |
| `ACCESSIBILITY_UNAVAILABLE` | Service unavailable or interrupted. See [Accessibility service](#accessibility-service) for `error.reason`. |
| `DEVICE_LOCKED` | Device is locked; regular UI tools are blocked. |
| `USER_UNLOCK_REQUIRED` | Requires manual unlock (first unlock after reboot, biometric prompt, unconfigured local credential, or non-empty input). |
| `LOCAL_CREDENTIAL_UNAVAILABLE` | Local credential could not be decrypted or is malformed; reconfigure on phone. |
| `UNLOCK_UNSUPPORTED` | System lock screen, nodes, or window state not safely recognized; unlock manually. |
| `UNLOCK_UI_UNAVAILABLE` | Screen woke and reveal ran, but no recognized unlock keyboard appeared; no credential entered. |
| `UNLOCK_INTERRUPTED` | System rejected input or lock screen changed mid-entry; stopped immediately. |
| `UNLOCK_FAILED` | Single local unlock attempt was not confirmed; automatic retries blocked. |
| `UNLOCK_RETRY_BLOCKED` | Prior attempt unconfirmed; verify and re-allow manually on the phone. |
| `UI_UNAVAILABLE` | Accessibility service returned no readable window hierarchy. |
| `WINDOW_UNAVAILABLE` | Secure window, password keyboard, or unverified overlay detected. |
| `SCREENSHOT_UNAVAILABLE` | System rejected screenshot capture (e.g., `FLAG_SECURE` surface). |
| `LOCATION_UNAVAILABLE` | Location provider unavailable or timed out. |

---

## 6. Harness / Agent Endpoints

1. **`POST /mcp`**: Official MCP SDK Streamable HTTP endpoint (`Authorization: Bearer <harnessToken>`; stateless, GET/DELETE return `405 Method Not Allowed`).
2. **`phone-bridge mcp --config <file>`**: Local `stdio` adapter forwarding over loopback HTTP to a running `serve` process.
3. **`POST /api/call`**: Direct debug invocation endpoint (`{"tool":"phone_status","args":{}}` with Harness Bearer auth).
4. **`GET /admin/status`**: Returns live online flag, paired device metadata (no secret), and `bridge: {version, protocol, supportedTools}`.
5. **`GET /health`**: Unauthenticated liveness probe returning `{ok, protocol, version}`.

> **Origin Guard**: Bridge validates both `Host` and `Origin` headers on HTTP requests and WebSocket upgrades, rejecting unexpected hosts or cross-origin requests.
