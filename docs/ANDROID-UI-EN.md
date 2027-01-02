[中文](ANDROID-UI.md) | **English**

# Android UI and Components

The Android client uses native Kotlin Views and supports Android 11+. Its main navigation is divided into **Connection**, **Access**, and **Settings**, with **App permissions** as a dedicated screen.

On first launch or whenever the disclaimer text changes, read the notice and wait three seconds before tapping **Agree and continue**. Your acceptance is stored only on this phone. Changing languages or installing an update with the same disclaimer does not trigger another prompt. If your build includes optional crash reporting, a non-dismissible **Crash reports** prompt then asks you to choose **Turn on** or **Keep off**, explaining that reports go to Google (Firebase Crashlytics) rather than your self-hosted Bridge, what is included and not attached, and that turning it off does not delete reports already sent to Google; nothing is turned on or sent before you choose (builds without Firebase config skip this step). Any app update prompt (and post-pairing notification permission request) waits until those steps finish. You can reopen **Disclaimer** at the bottom of **Settings** and close it at any time.

- **Connection**: Enter the Bridge root URL and one-time pairing code (or launch QR scanning), inspect live connection status, reconnect, or unpair. Plain HTTP requires explicitly enabling the local development toggle.
- **Access**: Manage two-tier pauses, per-app read/operate scope, and per-tool switches. The main screen lists device info, app list, notifications, clipboard, media, location, UI reading, screenshots, and interaction tools. Enabling a tool does not grant system permissions, and being connected does not guarantee a remote call will be allowed.
  - **File transfers** lets you choose or revoke a shared folder using the system picker. The list and transfer switches are independent. Enabling all tools cannot grant access to a phone folder.
- **Settings**: Configure tool call status notifications and optional Live Updates chips, open system settings for connection and tool-call notification categories, inspect automatic update checks or trigger a manual recheck, and view Android's actual grants, background restrictions, notification/media access, and ADB-equivalent input availability. Manufacturer auto-start permissions have no unified query API and always prompt for manual confirmation.
  - **Crash reports** (shown only in builds compiled with Firebase config): Toggle **Send crash reports** anytime for **Google (Firebase Crashlytics)** (crash, freeze, and basic session reports—not sent to your self-hosted Bridge). When enabled, reports include crash and freeze (ANR) stack traces, error types and messages, basic session info, device and OS info (such as model, Android version, memory, and storage), app version, and random installation IDs. The app does not attach tool errors, screen content, screenshots, clipboard, notifications, location, Bridge address, or credentials; unexpected crash error messages are sent as-is. Turning this off stops future sending and deletes reports still waiting on your phone, but does not delete reports already sent to Google (crash reports are typically kept for 90 days); see [Security Policy](../SECURITY.md) and [Firebase Privacy and Security](https://firebase.google.com/support/privacy).
  - **Accessibility** checks the system switch and the service connection separately. If the switch is on but the service is disconnected, check again shortly. If it stays disconnected, check for other automation tools or tap the row to turn the service off and back on in system settings. If an action was interrupted, check its result after the service reconnects before deciding whether to continue.
- **App permissions** supports search, multi-select across filters, batch updates, and manually adding package names. The catalog merges launchable apps, input methods, packages saved in both lists, and packages recently blocked by the accessibility service. When non-root Shizuku is enabled and authorized, the list labels newly discovered apps without auto-authorizing them.
  - **Allowlist** is the default mode. **Enable all listed apps** covers the entire catalog and all tools, including filtered-out apps. Unlisted and future newly installed apps remain denied by default.
  - Each time you choose **Blocklist** or **YOLO**, a dialog explains the risks and your sole responsibility. Wait three seconds before confirming, canceling, or dismissing it. Only tapping **Switch mode** changes the active mode. You can switch back to **Allowlist** without waiting.
  - When switching to **Blocklist**, selected apps can be restricted in the same confirmation step. Restricted apps sort to the top; allowing both reading and operations removes an app from the blocklist. All other apps are allowed by default.
  - **YOLO (allow all)** permits reading and operations for all apps. Both lists stay saved independently and YOLO displays only the effective outcome. Switching modes preserves tool switches, system grants, standalone unlock authorization, and pause states.
- **Local unlock settings**: Accessed from **Access** to separately authorize waking and unlocking. PIN/password inputs are masked and pattern setup uses sequential 3x3 grid selection. Credentials are encrypted locally on the phone only, excluded from view state, prefill, and autofill, and cleared when leaving the screen. Saving credentials preserves the current unlock authorization toggle, while **Enable all listed apps** leaves unlock authorization unchanged. After an unconfirmed input attempt, the user must verify and re-allow attempts on this screen.

## Localization Resources

The app follows the system language and also supports per-app language selection on Android 13+. Simplified Chinese and English are currently included. Default copy lives in `res/values/strings.xml`, and English copy lives in `res/values-en/strings.xml`. To add a language, create the matching `values-<locale>` directory with the same resource keys and format placeholders, register it in `res/xml/locales_config.xml`, and use `<plurals>` for count-sensitive strings.

## Component Interfaces

Implemented under `android/app/src/main/java/io/github/hsd221/phonebridge/ui/`, decoupled from Activity business state and the Bridge service:

| Component | Interface & Responsibility |
| --- | --- |
| `BridgeUi` | Supplies theme colors, typography, section cards, layout helpers, buttons, dialogs, and system bar insets |
| `Field` | `EditText` with persistent label and inline validation error; expose input via `input` and update validation via `error(String?)` |
| `ToggleRow` | Title, detail, and native `Switch`; `bind(Boolean)` syncs UI state without firing business callbacks |
| `ActionRow` | Title, live detail, full touch target, and disclosure arrow; `bindDetail(String, Int?)` syncs visible detail and accessibility description |
| `WidthBoundFrame` | Caps content width cleanly across phones, landscape, multi-window, and large screens while respecting display cutouts |
| `BridgeIconDrawable` | Vector icons drawn on a shared 24-unit grid with theme tinting |

```kotlin
val ui = BridgeUi(activity)
val content = ui.column()
val section = ui.section(content, "App scope")
val toggle = ui.toggle("Allow reading", "Access authorized apps only.") { enabled ->
    // Persist first; on failure display an error and re-bind the saved value.
    saveReadPermission(enabled)
}
section.addView(toggle)
toggle.bind(savedReadPermission)
ui.attach(activity, ui.scroll(content))
```

`BridgeUi.attach` configures `FLAG_SECURE`, system bar theming, and system/IME insets; views must be attached before configuring `InsetsController`. Components do not store credentials, request system permissions, or trigger navigation. Stable view IDs are supplied by callers for testing and extensibility.

## App Updates

The app checks for updates once at launch. Returning from the background or a screen such as **App permissions** does not trigger another check or prompt. Rotating the screen preserves the current check and any open prompt. If the check finishes after you leave the main screen, the result is available in **Settings → App updates**.

Tap **Download** to open the APK link in a browser. **Later** dismisses the prompt for this launch. **Skip this version** saves your choice on this device and silences prompts until a newer version is available. You can always check for updates and download a skipped version in **Settings**. If the app is up to date or the check fails, no prompt appears. After a failed check, you can retry or tap **View releases**.

The prompt and **Settings** show the same formatted Markdown release notes. The app shows Chinese notes when the app language is Chinese and English notes for all other languages. If the matching section is missing, the prompt simply announces the new version. In **Settings**, longer notes show a four-line preview that you can expand and collapse.

The app reads the latest 100 releases from this repository's GitHub Releases and selects the highest semantic version with a downloadable main app APK, including prereleases and excluding drafts. Prerelease numbers compare numerically (e.g., `pre.10` > `pre.9`), and a stable release ranks above prereleases of the same version. Update checks work without Bridge pairing and carry no device identity or token. Download URLs are restricted to this repository's matching release assets. You and Android control installation.

## Tool Call Status Notifications

Display options are configured under **Settings → Tool call status**. Consecutive calls share a single notification that remains visible for 5 seconds after the last call ends. Expanding the notification shows summaries, tool names, and outcomes for the last 3 calls. Pausing, changing authorizations, or disconnecting clears the prompt immediately.

After an action, the notification displays the target app and screen region when available—for example, `Tap · Bottom right · Calculator`. Controls are labeled by their center region, while swipes and compound gestures show the start and end regions of the first path. Batches display the individual tools actually executed. Immediate follow-up reads (`phone_ui`, `phone_screenshot`, or `phone_status`) are listed inside the expanded shade while keeping the preceding action as the primary title. The notification omits typed text, screen text, exact coordinates, location results, and request IDs, and the app persists no call history.

- **Live Updates status chip**: Off by default; uses standard Android Live Updates. Available to toggle only on Android 16+ when app notifications and the tool-call channel are enabled and the system permits Live Updates; otherwise the switch is disabled with an explanatory note. Whether and how the chip renders is controlled by the OS, while the same call notification remains in the shade.
  - App launches and screenshots use short labels. Android controls placement and opacity. If the chip obscures a page or screenshot, turn off **Live Updates status chip** under **Settings → Tool call status** and leave call notifications enabled. Screen captures never automatically hide call indicators.
- **Hide idle connection notification**: Opens system channel settings to disable only the **Phone Bridge connection** category while keeping app notifications and **Tool call status** enabled. The background connection stays active and call status continues to appear during calls; Android's active-apps task manager may still list the app.
- **Regular notifications** appear with the same 5-second retention whenever the chip toggle is off or unsupported; the channel can be managed independently via **Tool call notification settings**.

## Presentation and Interaction Conventions

- The app directory uses a single native `ListView`: selection actions, **Enable all listed apps**, and scope notes sit in a scrollable header; normal font scales pin the **Batch settings** bar to the bottom, while enlarged fonts scroll it inline. All controls remain reachable when the soft keyboard is open. `ListView.adapter.count` includes header views, so app counts subtract `headerViewsCount`.
- Colors come from `res/values/colors.xml` and `res/values-night/colors.xml`. System sans-serif typography scales in `sp`; descriptions wrap and pages scroll cleanly.
- Radii and spacing live in `BridgeUi`. Floating navigation uses a high-opacity light/dark surface with a hairline stroke, switching to a solid surface under high-contrast text settings to preserve legibility.
- Buttons respond immediately on touch-down with native ripple/highlight and a `0.97x` scale, restoring on release or cancel (`100 ms` press, `160 ms` release, fast-out easing, retargeting seamlessly from the current value).
- Rapid tab switches and keyboard navigation respond immediately. Scaling is disabled when Android's "Remove animations" setting is active while retaining color feedback; scrolling, fling physics, and switches use native Android widgets.
- Toggles preserve native checkable semantics, icons pair with text labels, and state does not rely on color alone. Controls re-bind persisted values after save attempts to avoid false success states.
- One-time codes stay out of Activity saved instance state and autofill; app windows retain `FLAG_SECURE`.

Emulator validation scope and limitations are documented in [TESTING-EN.md](TESTING-EN.md).
