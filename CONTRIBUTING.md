**English** | [简体中文](CONTRIBUTING.zh-CN.md)

# Contributing to Android Phone Bridge

Thank you for your interest in contributing to Android Phone Bridge! Please read this guide before opening an issue or pull request.

## Design Boundaries

Before proposing changes, keep the project's core security and architectural invariants in mind:

- **Non-root baseline**: Core capabilities rely on Android Accessibility and standard permissions. Optional enhancements use non-root Shizuku (shell UID 2000) through fixed interfaces — **do not** add root exploits or a generic shell execution tool.
- **Default-deny & least privilege**: All MCP tools and per-app permissions default to disabled. Read and action permissions stay separate, and sensitive operations (such as `phone_key`, `phone_lock`, `phone_gesture`, `phone_media_read`, and `phone_unlock`) require explicit per-tool grants.
- **Sensitive-window & privacy guards**: Keep `FLAG_SECURE` on the app UI, block remote inspection/interaction with Phone Bridge itself, lock screens, password keyboards, and unauthorized windows, and never write screen trees, screenshots, location, clipboard, or typed text to Bridge logs or disk.
- **No blind replay**: Side-effect operations that time out or disconnect mid-flight must surface `outcomeUnknown` rather than automatically retrying.

See [IMPLEMENTATION-EN.md](docs/IMPLEMENTATION-EN.md) and [PROTOCOL-EN.md](docs/PROTOCOL-EN.md) for architecture and contract details.

## Development Environment

### Bridge (Node.js / TypeScript)

- **Node.js**: `22+` (pinned to `22` in [`.node-version`](.node-version); `npm run package:binary` specifically requires Node.js 22 on Linux or Windows)
- **npm**: bundled with Node.js (use `npm ci` to install dependencies from `package-lock.json`)

### Android App

- **JDK**: 17
- **Android SDK** (`ANDROID_HOME` configured):
  - `platform-tools`
  - `platforms;android-35` and `platforms;android-36` (`compileSdk = 36`, `targetSdk = 35`)
  - `build-tools;35.0.0`
- **Gradle**: included via the Gradle Wrapper (`android/gradlew` / `android/gradlew.bat`, Gradle 8.11.1). No release keystore is required for local Debug or unsigned Release builds.

### Optional (Container & Emulator E2E)

- **Docker Engine + Docker Compose**: for building and smoke-testing the container image.
- **Android Emulator (`emulator-*`)**: for running instrumentation and end-to-end scripts.

> [!CAUTION]
> **Never run `npm run test:android*` against a personal physical phone.** Those scripts require an `emulator-*` serial, clear app data, reset permissions/accessibility settings, and inject synthetic locations or test lock credentials.

## Repository Layout

| Path | Purpose |
| :--- | :--- |
| `bridge/src/` | Node.js Bridge server, CLI, pairing/identity store, WebSocket broker, Zod protocol validation, and MCP server |
| `bridge/test/` | Bridge unit and integration tests (`tsx --test`, no Android device needed) |
| `android/app/` | Main Android app (`io.github.hsd221.phonebridge`), JVM unit tests (`src/test/`), and instrumentation tests (`src/androidTest/`) |
| `android/demo/` | Standalone demo app (`io.github.hsd221.phonebridge.demo`) used for UI testing and smoke verification |
| `scripts/` | Binary packaging (`package-binary.mjs`), smoke tests (`smoke-*.mjs`), and emulator test runners (`android-*.ts`) |
| `docs/` | Bilingual documentation (`*-EN.md` in English, `*.md` in Simplified Chinese) |

## Local Verification

Run the checks relevant to the areas you changed before opening a PR.

### 1. Bridge Checks (No Android SDK or Emulator Required)

```sh
npm ci
npm run check
npm test
npm run build
```

Optional packaging and container smoke checks (Linux / Windows for binary packaging; Docker required for container smoke):

```sh
npm run package:binary
node scripts/smoke-binary.mjs

docker build -t phone-bridge:local .
node scripts/smoke-container.mjs phone-bridge:local
```

### 2. Android Unit Tests, Lint, and Build (No Emulator Required)

```sh
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :demo:assembleDebug
```

On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`. To also verify Release lint and packaging (produces an unsigned APK when `PHONE_BRIDGE_KEYSTORE` is unset):

```sh
./gradlew :app:lintRelease :app:assembleRelease
```

Local builds do not require `google-services.json` and default to the zero-dependency `noFirebase` backend. Placing `android/app/google-services.json` enables optional Firebase Crashlytics; pass `-PdisableFirebase=true` to force a Firebase-free build (recommended when running instrumentation tests such as `AppUpdateUiTest` with a local config present).

### 3. Android Emulator E2E (Optional Locally; Runs in CI)

With a disposable Android emulator running (for example `emulator-5554`) and debug APKs built (`:app:assembleDebug :app:assembleDebugAndroidTest :demo:assembleDebug`):

```sh
npm run test:android -- emulator-5554
```

Additional targeted suites (`test:android:boot`, `test:android:unlock`, `test:android:unlock:shizuku`, `test:android:data`) are documented in [TESTING-EN.md](docs/TESTING-EN.md). When iterating on a single instrumentation class, you can install the debug/test APKs and invoke `adb -s emulator-5554 shell am instrument ...` directly.

## Pull Request Guidelines

1. **Discuss large changes first**: Before implementing new MCP tools, protocol changes, or permission model updates, open an issue to align on scope and design.
2. **Keep PRs focused**: Aim for one bug fix or feature per PR. Avoid unrelated refactoring, dependency upgrades, or formatting-only diffs on untouched files.
3. **Follow project style**:
   - Honor [`.editorconfig`](.editorconfig).
   - TypeScript must pass strict type checking (`npm run check`).
   - Kotlin follows `kotlin.code.style=official` and must pass Android Lint (`abortOnError = true`).
4. **Update tests and bilingual docs/strings when needed**:
   - Add or update unit/integration tests for behavior changes.
   - If user-facing UI copy changes, update both `android/app/src/main/res/values/strings.xml` (Simplified Chinese) and `android/app/src/main/res/values-en/strings.xml` (English).
   - If CLI options, protocol contracts, or documented behavior change, update both English (`docs/*-EN.md`) and Simplified Chinese (`docs/*.md`) documentation.
5. **Do not bump versions**: Leave `version` in `package.json` and `versionCode` / `versionName` in `android/app/build.gradle.kts` unchanged; maintainers manage release versioning.
6. **Keep secrets and local files out of Git**: Never commit `bridge.config.json`, `bridge-state.json`, `.env`, keystores, credentials, `android/app/google-services.json`, `android/app/src/*/google-services.json`, or personal device logs.
7. **Commit messages**: Use clear [Conventional Commits](https://www.conventionalcommits.org/) style matching the repository history (e.g., `fix(android): ...`, `feat(bridge): ...`, `docs: ...`, `test: ...`).

## Reporting Bugs & Security Vulnerabilities

- **Bugs & feature requests**: Open a GitHub Issue with reproduction steps, environment details (OS, Node.js version, Android version / ROM if applicable), and relevant non-sensitive logs.
- **Security vulnerabilities**: Please **do not** disclose security issues (such as authentication bypasses, sensitive-window leaks, or credential exposure) in public issues or PRs. Report them privately via [GitHub Private Vulnerability Reporting](https://github.com/hsd221/android-phone-bridge/security/advisories/new) (**Security → Advisories → Report a vulnerability**).

## License

By contributing to this repository, you agree that your contributions will be licensed under the [Apache License 2.0](LICENSE).
