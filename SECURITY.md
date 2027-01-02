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
- **Optional crash reporting**: Builds compiled with `google-services.json` declare only Firebase Crashlytics directly (transitively including `firebase-sessions`, with no Analytics or `AD_ID`), disabled and uninitialized by default until explicit opt-in in the main process, and toggleable anytime in Settings (disabling deletes reports waiting to be sent). Once enabled, it sends basic session events and crash/ANR reports, including crash and freeze (ANR) stack traces, error types and messages, device and OS info (such as model, Android version, memory, and storage), app version, and a random installation ID. The app does not attach tool errors, screen content, screenshots, clipboard, notifications, location, Bridge address, or credentials; unexpected crash (uncaught exception) error messages are sent as-is. Builds without `google-services.json` omit Firebase completely.

## Reporting a Vulnerability

Do not open public Issues, Pull Requests, or Discussions for security vulnerabilities.

Submit reports privately through [GitHub Private Vulnerability Reporting](https://github.com/hsd221/android-phone-bridge/security/advisories/new) under **Security → Advisories → Report a vulnerability**. Include the affected component and version, reproduction steps, impact assessment, and redacted logs without tokens or pairing codes.
