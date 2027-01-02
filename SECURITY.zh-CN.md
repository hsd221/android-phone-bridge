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
- **可选崩溃上报**：含 `google-services.json` 的构建直接依赖仅声明 Firebase Crashlytics（会传递引入 `firebase-sessions`，不含 Analytics 与 `AD_ID`），默认不启用且未在主进程显式同意前不初始化，可在“设置”中随时开关（关闭会删除手机里尚未发出的报告）。开启后会上报基础会话事件与崩溃/无响应报告，包含崩溃与无响应堆栈、错误类型和提示文字、设备与系统信息（如型号、系统版本、内存与存储等）、应用版本及随机安装编号；应用不会主动附带工具报错、屏幕内容、截图、剪贴板、通知、定位、Bridge 地址或凭据，但意外崩溃自带的错误文字（未捕获异常消息）会按原样发送。无该配置的构建完全不含 Firebase。

## 上报安全漏洞

请勿在公开 Issue、Pull Request 或讨论区披露安全漏洞。

请通过 [GitHub 私密漏洞上报](https://github.com/hsd221/android-phone-bridge/security/advisories/new) 提交，入口位于仓库 **Security → Advisories → Report a vulnerability**。上报时请附带受影响模块与版本、复现步骤、影响说明及已脱敏日志，切勿包含真实令牌、配对码或锁屏凭据。
