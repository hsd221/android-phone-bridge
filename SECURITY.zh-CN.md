[English](SECURITY.md) | **简体中文**

# 安全策略

## 支持的版本

仅对当前正式版本及 `main` 分支提供安全修复：

| 版本 | 是否维护 |
| :--- | :--- |
| `0.4.x` | 是 |
| `< 0.4.0` | 否 |

## 核心安全边界

- **默认拒绝**：所有 MCP 工具与分应用权限默认关闭，读取与操作权限分离。
- **免 Root 且无通用 Shell**：增强通道仅通过固定 Binder 接口使用非 Root Shizuku（`shell` UID 2000），不提供提权或通用命令行执行。
- **敏感窗口拦截**：主应用界面启用 `FLAG_SECURE`，禁止远程访问自身包名，并拦截锁屏、密码键盘及未授权窗口。
- **凭据隔离**：手机端令牌与可选本地解锁凭据使用 Android Keystore AES-GCM 加密存储且禁用云备份；Bridge 仅存设备令牌的 SHA-256 散列，不落盘屏幕树、截图、定位、剪贴板与输入文本。
- **校验发布产物**：安装 Release 提供的 APK、二进制或容器归档前，先核对 GitHub Releases 页面显示的对应 SHA-256 摘要。
- **可选崩溃上报（Firebase Crashlytics）**：
  - **构建开关**：仅在存在 `android/app/google-services.json` 且未传入 `-PdisableFirebase=true` 时接入；`.github/workflows/distribution.yml` 将 `GOOGLE_SERVICES_JSON_BASE64` 视为可选（不代表已发布的 Release APK 一定包含或一定不含 Firebase，需以具体构建为准）。未满足条件时编译为零依赖的 `src/noFirebase` 空实现。如果特别介意手机里出现任何 Firebase 组件，可直接从源码自行构建（不放 `android/app/google-services.json`，或加上 `-PdisableFirebase=true`）：构建会跳过 Firebase 插件与依赖，产物不含 Firebase SDK 字节码（不会弹出提示或显示相关设置项，也不含 Firebase SDK 类、额外权限或 Firebase 网络活动；仅保留不生效的 `firebase_crashlytics_collection_enabled=false` 清单元数据及未启用的封装代码、界面文案与资源 ID）。
  - **接收方与依赖**：报告发送给 **Google（Firebase Crashlytics）**，而非用户自建的 Bridge。直接依赖仅声明 `firebase-crashlytics`（BOM `35.3.0`），会传递引入 `firebase-sessions`（基础会话事件与随机会话 ID）及 Firebase Installations（Firebase 安装 ID / FID，其变更会触发 Crashlytics 安装 UUID 轮换）等组件，不含 Firebase Analytics 与 `AD_ID`。
  - **默认关闭与进程隔离**：默认设置 `firebase_crashlytics_collection_enabled=false` 并通过 `tools:node="remove"` 移除 `FirebaseInitProvider`；用户选择独立保存在 `crash_reporting` `SharedPreferences` 中，仅在主进程显式同意后才初始化。从未选或关闭切到开启时会先清除未发出的旧缓存报告再开启采集；关闭时会停用自动上传（`setCrashlyticsCollectionEnabled(false)`）并删除本地未发出的报告，若当前进程尚未初始化则不会为了关闭而初始化 Firebase。
  - **上报范围**：开启后会发送崩溃与无响应（ANR）堆栈、错误类型和提示文字、基础会话事件、设备与系统信息（如型号、Android 版本、内存与存储等）、应用版本及随机安装标识。应用不会主动附带工具报错、屏幕内容、截图、剪贴板、通知、定位、Bridge 地址或凭据，但意外崩溃自带的错误文字（未捕获异常消息）会按原样发送。
  - **网络元数据与保留期限**：通过 HTTPS 上传至 Google 时会涉及 IP 地址等标准 Firebase 服务数据（用于安全防护、滥用防范与基础设施维护）。关闭 Crashlytics 仅会停止自动上传并删除**本地尚未发出的报告**，无法追溯删除已上传至 Google 的报告，也不会通过 API 删除 FID、在当前进程卸载 `FirebaseApp`（下次冷启动会跳过初始化）或取消已在传输中的 HTTPS 请求；同进程内此后缓存的任何报告不会自动上传，并在重新开启前通过 `clearPending = true` 清除。根据 [Firebase 隐私与安全文档](https://firebase.google.com/support/privacy)，Crashlytics 堆栈、关联标识及 Crashlytics 安装 UUID 通常保留 90 天后进入删除队列；Firebase 安装 ID（FID）会保留至通过 API 显式删除，此后在 180 天内清除。

## 上报安全漏洞

请勿在公开 Issue、Pull Request 或讨论区披露安全漏洞。

请通过 [GitHub 私密漏洞上报](https://github.com/hsd221/android-phone-bridge/security/advisories/new) 提交，入口位于仓库 **Security → Advisories → Report a vulnerability**。上报时请附带受影响模块与版本、复现步骤、影响说明及已脱敏日志，切勿包含真实令牌、配对码或锁屏凭据。
