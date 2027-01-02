**English** | [简体中文](SECURITY.zh-CN.md)

# Security Policy

## Supported Versions

Security updates target the current release and active `main` branch:

| Version | Supported |
| :--- | :--- |
| `0.4.x` | Yes |
| `< 0.4.0` | No |

## Security Boundaries

- **Default-deny**: All MCP tools and per-app permissions start disabled, with read and operate scopes separated.
- **No root or generic shell**: Optional enhancements use non-root Shizuku (`shell` UID 2000) through fixed Binder interfaces; root exploits and generic shell tools are excluded.
- **Sensitive-window protection**: Phone Bridge applies `FLAG_SECURE` to its own UI, hard-blocks remote access to its own package, and aborts on lock screens, password keyboards, and unauthorized windows.
- **Credential isolation**: Device tokens and local unlock credentials use Android Keystore AES-GCM with `allowBackup="false"`. The Bridge stores only SHA-256 hashes of device tokens and never writes screen trees, screenshots, location, clipboard, or input text to disk.
- **Release verification**: Verify downloaded APKs, binaries, and container archives against the SHA-256 digests shown on GitHub Releases.
- **Optional crash reporting (Firebase Crashlytics)**:
  - **Build gating**: Compiled only when `android/app/google-services.json` is present and `-PdisableFirebase=true` is not passed; `.github/workflows/distribution.yml` treats `GOOGLE_SERVICES_JSON_BASE64` as optional (check the specific build rather than assuming published Releases include or exclude Firebase). Builds without it compile the zero-dependency `src/noFirebase` stub. If you strongly prefer zero Firebase components on your device, build from source without `android/app/google-services.json` (or with `-PdisableFirebase=true`): the build skips Firebase plugins and dependencies, and the resulting APK excludes Firebase SDK bytecode (no prompt or Settings entry is shown, and no Firebase SDK classes, added permissions, or Firebase network activity are included—only the inert `firebase_crashlytics_collection_enabled=false` manifest metadata and unused wrapper code, UI strings, and resource IDs remain).
  - **Recipient & dependencies**: Reports are sent to **Google (Firebase Crashlytics)**, not your self-hosted Bridge. The build directly declares only `firebase-crashlytics` (BOM `35.3.0`), transitively pulling in components including `firebase-sessions` (basic session events and random session IDs) and Firebase Installations (Firebase Installation ID / FID, whose changes rotate the Crashlytics Installation UUID); Firebase Analytics and `AD_ID` are excluded.
  - **Default-off & isolation**: Collection starts disabled (`firebase_crashlytics_collection_enabled=false`) with `FirebaseInitProvider` removed (`tools:node="remove"`). Your choice is stored separately in `crash_reporting` `SharedPreferences` and Firebase is initialized only in the main process after explicit opt-in. Enabling from undecided or disabled clears pending unsent reports before turning on collection; disabling turns off automatic upload (`setCrashlyticsCollectionEnabled(false)`) and deletes unsent local reports without initializing Firebase if it has not been initialized.
  - **Data scope**: When enabled, reports include crash/ANR stack traces, error types and messages, basic session events, device and OS info (such as model, Android version, memory, and storage), app version, and random installation identifiers. The app does not attach tool errors, screen content, screenshots, clipboard, notifications, location, Bridge address, or credentials; unexpected crash (uncaught exception) error messages are sent as-is.
  - **Network metadata & retention**: HTTPS uploads to Google involve standard Firebase Service Data such as IP addresses (for security, abuse prevention, and infrastructure maintenance). Turning off Crashlytics stops automatic uploads and deletes **unsent local reports** only—it does not retroactively delete reports already uploaded to Google, delete the FID via API, unload `FirebaseApp` in the current process (the next cold start skips initialization), or cancel in-flight HTTPS requests; any report cached later in the same process is not auto-uploaded and is cleared via `clearPending = true` before re-enabling. Per [Firebase Privacy and Security](https://firebase.google.com/support/privacy), Crashlytics stack traces, associated identifiers, and Crashlytics Installation UUIDs are typically retained for 90 days before queuing for deletion; Firebase Installation IDs (FIDs) are retained until explicitly deleted via API (then purged within 180 days).

## Reporting a Vulnerability

Do not open public Issues, Pull Requests, or Discussions for security vulnerabilities.

Submit reports privately through [GitHub Private Vulnerability Reporting](https://github.com/hsd221/android-phone-bridge/security/advisories/new) under **Security → Advisories → Report a vulnerability**. Include the affected component and version, reproduction steps, impact assessment, and redacted logs without tokens or pairing codes.
