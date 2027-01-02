[English](CONTRIBUTING.md) | **简体中文**

# 参与贡献指南

感谢你对 Android Phone Bridge 的关注！在提交 Issue 或 Pull Request 之前，请先阅读本指南。

## 设计边界与安全原则

在设计新功能或修改现有逻辑时，请遵守以下核心约束：

- **无 Root 基线**：核心能力依赖 Android 无障碍服务与系统标准权限；增强能力仅通过固定接口使用非 Root Shizuku（shell UID 2000）。**不要**引入 Root 提权逻辑或通用 Shell 执行工具。
- **默认拒绝与最小权限**：所有 MCP 工具与分应用权限默认关闭，读取与操作分开授权；敏感工具（如 `phone_key`、`phone_lock`、`phone_gesture`、`phone_media_read`、`phone_unlock`）需单独授权。
- **敏感窗口与隐私防护**：保持主应用界面的 `FLAG_SECURE` 保护，拦截对本应用自身、锁屏、密码键盘及未授权窗口的远程读取或操作；严禁将屏幕树、截图、定位、剪贴板或输入文本写入 Bridge 日志或磁盘。
- **不盲目重放**：已下发但在断线或超时后结果未确认的操作，必须返回 `outcomeUnknown` 交由调用方核对状态，不可自动重试。

架构与通信契约细节可参考 [IMPLEMENTATION.md](docs/IMPLEMENTATION.md) 与 [PROTOCOL.md](docs/PROTOCOL.md)。

## 本地开发环境

### Bridge（Node.js / TypeScript）

- **Node.js**：`22+`（[`.node-version`](.node-version) 固定为 `22`；其中 `npm run package:binary` 明确要求在 Linux 或 Windows 上使用 Node.js 22）
- **npm**：随 Node.js 自带（建议使用 `npm ci` 按 `package-lock.json` 安装依赖）

### Android 客户端

- **JDK**：17
- **Android SDK**（配置好 `ANDROID_HOME`）：
  - `platform-tools`
  - `platforms;android-35` 与 `platforms;android-36`（`compileSdk = 36`，`targetSdk = 35`）
  - `build-tools;35.0.0`
- **Gradle**：仓库已自带 Gradle Wrapper（`android/gradlew` / `android/gradlew.bat`，Gradle 8.11.1）。本地编译 Debug 包或未签名 Release 包无需配置签名证书。

### 可选环境（容器与模拟器端到端测试）

- **Docker Engine + Docker Compose**：用于构建并运行容器冒烟测试。
- **Android 模拟器（`emulator-*`）**：用于运行 Instrumentation 与端到端测试脚本。

> [!CAUTION]
> **严禁在个人日常真机上运行 `npm run test:android*`。** 相关脚本限定 `emulator-*` 序列号，并会在执行过程中清空应用数据、修改系统权限/无障碍设置，以及注入模拟定位或测试锁屏凭据。

## 仓库目录导览

| 目录 | 职责说明 |
| :--- | :--- |
| `bridge/src/` | Node.js Bridge 服务端、CLI、配对与身份存储、WebSocket 调度、Zod 协议校验及 MCP 服务 |
| `bridge/test/` | Bridge 单元测试与集成测试（`tsx --test`，无需 Android 设备） |
| `android/app/` | Android 主应用（`io.github.hsd221.phonebridge`）、JVM 单测（`src/test/`）及设备测试（`src/androidTest/`） |
| `android/demo/` | 独立演示应用（`io.github.hsd221.phonebridge.demo`），用于交互演示与端到端回归 |
| `scripts/` | 单文件打包（`package-binary.mjs`）、冒烟脚本（`smoke-*.mjs`）及模拟器测试入口（`android-*.ts`） |
| `docs/` | 中英文双语文档（`*-EN.md` 为英文，`*.md` 为简体中文） |

## 本地验证命令

提交 PR 前，请根据修改范围运行对应检查。

### 1. Bridge 检查（无需 Android SDK 或模拟器）

```sh
npm ci
npm run check
npm test
npm run build
```

可选的单文件打包与容器冒烟验证（二进制打包支持 Linux / Windows；容器冒烟需要 Docker）：

```sh
npm run package:binary
node scripts/smoke-binary.mjs

docker build -t phone-bridge:local .
node scripts/smoke-container.mjs phone-bridge:local
```

### 2. Android 单测、Lint 与构建（无需模拟器）

```sh
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :demo:assembleDebug
```

Windows PowerShell 请使用 `.\gradlew.bat`。如需同时检查 Release 构建与 Lint（未设置 `PHONE_BRIDGE_KEYSTORE` 时会产出未签名 APK）：

```sh
./gradlew :app:lintRelease :app:assembleRelease
```

本地构建无需 `google-services.json`，默认使用零依赖的 `noFirebase` 实现。放置 `android/app/google-services.json` 后会自动启用可选的 Firebase Crashlytics；传入 `-PdisableFirebase=true` 可强制禁用（若本地保留了该文件，运行 `AppUpdateUiTest` 等仪器测试时建议加上此参数）。

### 3. Android 模拟器端到端测试（本地可选，CI 会自动执行）

在启动专用测试模拟器（例如 `emulator-5554`）并编好测试包（`:app:assembleDebug :app:assembleDebugAndroidTest :demo:assembleDebug`）后运行：

```sh
npm run test:android -- emulator-5554
```

其余专项脚本（`test:android:boot`、`test:android:unlock`、`test:android:unlock:shizuku`、`test:android:data`）说明见 [TESTING.md](docs/TESTING.md)。本地调试单个测试类时，可直接安装测试 APK 后运行 `adb -s emulator-5554 shell am instrument ...`。

## Pull Request 规范

1. **重大改动先沟通**：新增 MCP 工具、修改通信协议或调整权限模型前，建议先开 Issue 对齐设计方案。
2. **保持 PR 聚焦**：每个 PR 尽量只解决一个问题或完成一个特性，避免夹带无关重构、批量升级依赖或未修改文件的格式调整。
3. **遵循代码风格**：
   - 遵守 [`.editorconfig`](.editorconfig) 的缩进与换行约定。
   - TypeScript 需通过严格类型检查（`npm run check`）。
   - Kotlin 遵循 `kotlin.code.style=official`，且必须通过 Android Lint（`abortOnError = true`）。
4. **同步补充测试与双语文本**：
   - 逻辑变更请补充或更新对应单元测试/集成测试。
   - 修改界面文案时，请同时更新 `android/app/src/main/res/values/strings.xml`（简体中文）与 `android/app/src/main/res/values-en/strings.xml`（英文）。
   - 修改 CLI 参数、协议契约或对外行为时，请同步更新英文（`docs/*-EN.md`）与中文（`docs/*.md`）文档。
5. **不要修改版本号**：请保持 `package.json` 的 `version` 与 `android/app/build.gradle.kts` 的 `versionCode` / `versionName` 不变，版本发布由维护者统一处理。
6. **严禁提交敏感与本地文件**：切勿提交 `bridge.config.json`、`bridge-state.json`、`.env`、签名密钥、真实令牌、`android/app/google-services.json`、`android/app/src/*/google-services.json` 或包含隐私内容的设备日志。
7. **提交信息格式**：遵循仓库现有的 [Conventional Commits](https://www.conventionalcommits.org/) 风格（例如 `fix(android): ...`、`feat(bridge): ...`、`docs: ...`、`test: ...`）。

## 问题反馈与安全漏洞披露

- **Bug 与功能建议**：请在 GitHub Issue 中提供复现步骤、环境信息（操作系统、Node.js 版本、Android 版本或厂商 ROM）以及脱敏后的日志。
- **安全漏洞**：请**不要**在公开 Issue 或 PR 中披露认证绕过、敏感界面泄露、凭据暴露等安全漏洞。请通过 [GitHub 私密漏洞上报](https://github.com/hsd221/android-phone-bridge/security/advisories/new)（**Security → Advisories → Report a vulnerability**）私密提交。

## 开源协议

向本仓库提交贡献即表示你同意将贡献内容按 [Apache License 2.0](LICENSE) 协议授权。
