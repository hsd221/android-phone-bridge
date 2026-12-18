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

## Reporting a Vulnerability

Do not open public Issues, Pull Requests, or Discussions for security vulnerabilities.

Submit reports privately through [GitHub Private Vulnerability Reporting](https://github.com/hsd221/android-phone-bridge/security/advisories/new) under **Security → Advisories → Report a vulnerability**. Include the affected component and version, reproduction steps, impact assessment, and redacted logs without tokens or pairing codes.
