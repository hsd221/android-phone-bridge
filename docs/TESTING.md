**中文** | [English](TESTING-EN.md)

# 测试与设备验收记录

> **记录窗口**：2026-10-27 至 2026-12-17（含后续版本专项回归补充）
> **说明**：模拟器与 CI 全绿用于验证协议逻辑与 AOSP 行为；不同厂商定制 ROM 的后台限制、通知展示与锁屏布局差异较大，实体手机兼容情况仍需以真机实测为准。

---

## 一、自动化测试与构建检查

### 1. 全量检查命令
```sh
# 依赖安装与类型检查
npm ci
npm run check

# Bridge 服务端测试与编译
npm test
npm run build

# Android JVM 单测、Lint 与 APK 构建
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :demo:assembleDebug
```

发布构建额外运行 `./gradlew :app:lintRelease :app:assembleRelease`（签名环境变量见 [DEPLOYMENT.md](DEPLOYMENT.md)）。交付前需核对版本与递增 `versionCode`、签名证书一致性、非调试标志及 Release 附件的 SHA-256 摘要；测试夹具仅编入独立测试 APK。

### 2. 单文件程序与容器冒烟

在 Node.js 22 环境下构建当前系统的独立 SEA 程序并运行隔离冒烟测试：

```sh
npm run package:binary
node scripts/smoke-binary.mjs

docker build -t phone-bridge:local .
node scripts/smoke-container.mjs phone-bridge:local
```

- `smoke-binary.mjs` 将二进制复制到无 `node_modules` 的临时目录并从子进程 `PATH` 中移除 `node`，验证初始化防覆盖、`serve`、配对码覆盖与重放拒绝、凭据散列、重启保留身份、`stdio` MCP 与 `revoke`。
- `smoke-container.mjs` 使用隔离容器、临时卷与随机端口验证非 Root 运行、只读根文件系统、健康检查、配对以及删容器重建后的配置和身份持久化，结束后自动清理测试资源，不改动现有部署配置。

常规 CI 在 Linux x64 与 Windows x64 运行单文件测试，在 Linux x64 运行容器测试。`distribution.yml` 工作流在手动触发时构建三平台单文件与多架构容器镜像；推送 `v*` 标签时会额外在受保护 `release` 环境中完成 Android Release APK 签名与证书指纹校验、按版本推送多架构镜像至 `ghcr.io/hsd221/android-phone-bridge`（仅稳定版标签 `vX.Y.Z` 同步更新 `:latest`），并自动创建 GitHub Release 草稿上传 APK、三平台二进制与 `phone-bridge-container.tar`。

### 3. 核心单元测试覆盖
- **Bridge 服务端测试**：临时启动真实 HTTP 与 WebSocket 监听，使用官方 MCP SDK 客户端分别测试 Streamable HTTP 与 `stdio`，覆盖一次性配对码、散列持久化与单向撤销、Harness/手机凭证隔离、Host/Origin 校验、严格参数检查、超时取消、迟到响应丢弃与断线不重放。
- **Android JVM 单元测试**：验证默认拒绝、读写分权、两级暂停、设备凭据存储、请求去重、超时判断、时钟偏差容忍、版本号比较及通知摘要生成逻辑。

---

## 二、Android 模拟器端到端闭环

> ⚠️ **运行前提**：
> **模拟器测试脚本仅限在专用、干净的测试模拟器（`emulator-*`）上运行**。执行过程中会清空应用数据并注入模拟定位，**不要在个人日常手机上运行**。

### 1. 常规端到端闭环
在已启动 Android 15（API 35）x86_64 模拟器的前提下执行：

```sh
# 常规端到端闭环（权限 UI、状态刷新、UI 感知、手势交互与断网重连自愈）
npm run test:android -- emulator-5554

# 包含非 Root Shizuku 路径的完整闭环（需模拟器内已启动 Shizuku）
npm run test:android -- emulator-5554 --shizuku
```

- **权限管理专项（`PermissionManagementTest`）**：包含 6 个用例，验证应用搜索、跨筛选多选、旋转恢复、批量设置、一键全部开启、输入法分类、白名单/黑名单/YOLO 切换、名单恢复与通知过滤；传入 `--shizuku` 时额外校验可发现至少一个常规启动列表不可见的应用。
- **断网恢复自愈**：测试期间关闭模拟器 Wi-Fi 与移动数据后再恢复，确认 APK 在不重新打开页面的前提下自动重连 Bridge 并响应后续 MCP 调用。
- **交互设计回归（`DesignImprovementsTest`）** 通过独立测试 APK 和真实 MCP 检查不可见父级下的可见子控件、布局折叠、选中和勾选状态、稳定等待、批次条件拦截及最近可点父级。也检查节点/坐标长按、`HOME`/`BACK`/`ENTER`/`TAB` 按键、截图缩放比例、前台包名变动、逐应用操作拒绝与暂停拦截。
- **截图重试** 由 JVM 的 `ScreenshotTest` 模拟截图和压缩阶段的窗口事件，验证单次重拍及窗口变化、拒绝、取消等停止条件。`DesignImprovementsTest` 在真实系统截图流程中模拟同一窗口变化，`DeviceSmokeTest` 检查开启重试后的缩略图与应用权限拒绝。

### 2. 开机冷启动恢复测试
```sh
npm run test:android:boot -- emulator-5554
```
脚本写入测试配置后触发 `adb reboot`，重启后在不打开主 APK 界面的前提下（仅滑开无密码测试锁屏），由主机侧 MCP 客户端轮询确认 `BootReceiver` 拉起 `BridgeService`、恢复 Keystore 加密连接，并完成无障碍、后台定位与应用启动验证。

---

## 三、自动化覆盖矩阵

| 检查项 | 环境与范围 | 执行入口 |
| :--- | :--- | :--- |
| Bridge 类型检查、测试与构建 | Node.js 22；Ubuntu / Windows；HTTP 与 `stdio` MCP、旧版错误映射、自省、严格校验及 `outcomeUnknown` | `npm run check`、`npm test`、`npm run build` |
| Android JVM 单测 | JDK 17 / Gradle 8.11.1；策略门禁、请求去重、本地凭据、版本比较及调用通知状态 | `:app:testDebugUnitTest` |
| Android Debug / Release | compileSdk 36 / targetSdk 35；双构建 Lint 与 Debug/Release/Test/Demo APK | `:app:lintDebug`、`:app:lintRelease`、`:app:assembleDebug`、`:app:assembleRelease` |
| 模拟器 MCP 与界面 | API 35、36、36.1；权限管理、调用通知、自动更新、读屏、截图、手势、输入、拒绝与断网恢复 | `npm run test:android -- <serial>` |
| 交互设计专项 | 不可见父节点可见子孙、长按、系统按键、缩放比例、前台包名与暂停校验 | `DesignImprovementsTest`（由 smoke 脚本启动） |
| 冷启动与本地解锁 | API 35 专用模拟器；重启后台恢复及合成锁屏凭据解锁 | `test:android:boot`、`test:android:unlock` |
| 非 Root Shizuku | API 35 专用模拟器（shell UID 2000）；本地解锁、固定输入通道、断连与降级边界 | `test:android:unlock:shizuku` |
| 剪贴板与媒体读取 | API 35 专用模拟器；UID 2000 后台剪贴板、媒体权限、大小限制与 MCP 二进制输出 | `test:android:data` |
| 双向文件传输 | API 35 专用模拟器，系统目录授权、双向逐字节比对、重名冲突、缩略图解码与暂停 | `test:android:data` |
| 交付 APK 核验 | 版本与递增 `versionCode`、原证书连续性、非调试标志、无测试夹具/运行配置与远端 SHA-256 摘要 | 发布前本地审计与上传后回下载校验 |

具体提交的 CI 结果见 [GitHub Actions](https://github.com/hsd221/android-phone-bridge/actions)。GitHub Actions 显式配置了 `platform-tools`、`platforms;android-35`、`platforms;android-36` 与 `build-tools;35.0.0`；Bridge 跑在 Ubuntu 与 Windows，模拟器矩阵覆盖 API 35、36 与 36.1（其中 API 35 额外执行冷启动、本地解锁、Shizuku 与剪贴板/媒体专项）。

---

## 四、实体真机人工验收（10 步）

实体手机接入可按以下流程逐项核验：

1. **启动与配对**：运行 Bridge 并接入 MCP 客户端，生成配对码；安装主 APK 并完成配对。
2. **默认拒绝校验**：未启用任何工具开关时，调用 `phone_status` 应正常返回；调用 `phone_location`、`phone_ui` 等应返回 `CAPABILITY_DENIED`。
3. **系统授权与工具开启**：按需开启工具开关、无障碍服务、精确/始终定位与通知权限；在 Android 15 或定制 ROM 上遇到窗口 `APP_DENIED` 时，按需在应用权限中放行系统桌面 Launcher（如 `com.android.launcher3` 或厂商桌面）及 `com.android.systemui`。
4. **Demo 应用闭环**：从源码编译或 CI 产物获取 `demo-debug.apk`，或改用计算器等单个系统应用验证；放行读写权限后，执行 `phone_open_app` → `phone_ui` → `phone_input` → `phone_tap` → `phone_ui`。
5. **安全边界拦截**：切换至未授权应用、弹出软键盘或处于密码/锁屏界面时，确认截屏与交互请求均被拦截。
6. **两级暂停**：从通知栏点击“暂停操作”确认读取可用、操作被拒；点击“暂停全部”确认除 `phone_status` 外全部被拒。
7. **切网与防重放**：在请求执行或排队中切换/断开手机网络，重连后确认未完成的变动动作不会重新触发。
8. **解绑撤销**：测试在线解绑与离线解绑，确认连接即时断开且旧凭证失效。
9. 测试可选的 **Shizuku 增强** 时，启动非 Root Shizuku 并开启此功能，用 `phone_status` 传入 `{"compact":false}` 确认可用，并测试应用启动与输入路径。
10. **机型兼容记录**：记录具体机型、ROM 版本、响应耗时与电池优化/自启动设置。

---

## 五、系统边界

1. **权限边界**：不使用 Root 提权漏洞、不提供通用 Shell 入口，也不支持静默抓取短信、相册或跨应用读取私有数据库。
2. **无障碍可见性**：UI 树解析依赖 Android Accessibility API，对无障碍隐藏节点或开启安全保护（`FLAG_SECURE`）的窗口无法读取。
3. **操作非事务性**：系统底层派发手势或按键后无法撤销，授权敏感应用前建议先在演示应用中充分验证流程。
4. **定制 ROM 保活**：物理真机长期后台保活依赖设备使用者在系统设置中手动放行自启动与电池优化限制。

---

## 六、各版本专项回归摘要

- **0.2.0 原生界面回归**（[ANDROID-UI.md](ANDROID-UI.md)）：在 API 35 专用模拟器完成权限管理（批量修改原子性、跨搜索旋转多选、一键全开范围）、6 组前端表单/旋转/动效用例、`AppUpdatesTest` 与 `AppUpdateUiTest`（模拟发布源校验、旋转去重、后台完成推迟弹窗、限定仓库下载地址）以及 8 组分辨率/字号/横屏/键盘展开矩阵（`411dp` 浅深色、`320x640dp` 字号 1/1.5/2、`640x360dp` 字号 1/2、搜索键盘展开）。可用以下命令在未配对专用模拟器复采界面布局图：
  ```sh
  adb -s emulator-5554 shell am instrument -w -r \
    -e class 'io.github.hsd221.phonebridge.FrontendInteractionTest#captureUnpairedScreensForVisualReview' \
    -e permissionUiTest true -e captureUi true \
    io.github.hsd221.phonebridge.test/androidx.test.runner.AndroidJUnitRunner
  ```
- **0.3.0 本地解锁（`test:android:unlock`）**：在 AOSP API 35 模拟器通过真实 MCP 覆盖无密码消锁、PIN、文字密码与图案解锁，验证独立授权隔离、相交第三方遮挡窗口拦截、壁纸态一次受限上滑展示、已有部分输入拒绝以及失败/取消后持久阻止重试。在实体机 Redmi K70（HyperOS 3.0.307，`0.3.0-pre.1` 至 `pre.5`）测试期间定位到厂商自动确认 PIN 键盘使用 `cancel_button` / `back_button` 空输入标识（见 `KeyguardPinViewController` 相关行为），后续在布局模型与执行器单测中加入对应兼容与空态守卫；实体厂商 ROM 的真机解锁成功路径仍需对应真机实测确认。
- **非 Root Shizuku 解锁与输入（`test:android:unlock:shizuku`）**：在 API 35 专用模拟器下载并校验固定版本 Shizuku 13.6.0（SHA-256 核验，shell UID 2000），验证 PIN/密码/图案走 `path=shizuku` 成功、输入后 Binder 死亡触发中断并锁定重试、服务预先断开时回退无障碍，以及临时无障碍标志恢复。
- **调用状态提示与 Live Updates**：`ToolCallStatusTest`、`ToolCallNotificationTest`、`NotificationSystemUiTest` 与 `NotificationPermissionTest` 覆盖并发合并、最后一次调用后保留 5 秒、关闭“手机工具桥连接”类别后仍保持调用通知展示以及通知权限拒绝禁用开关，覆盖 API 35、36 与 36.1；Live Updates 胶囊最终视觉样式由设备系统决定。
- **扫码配对与分发冒烟**：使用 `npx tsx scripts/generate-qr-camera-fixture.ts /tmp/phone-bridge-qr-camera.png` 配合模拟器 `-camera-back imagefile:<绝对路径>` 验证了终端 ANSI 二维码重构图 → Camera2 YUV → ZXing → 地址确认的端到端链路（`PairingQrUiTest#cameraImageQrReturnsToTheSameConfirmationFlow`），并完成单文件二进制与 Docker Compose 隔离冒烟。
- **后台剪贴板与有界媒体读取（`test:android:data`）**：在 API 35 专用模拟器（`0.3.1-pre.1`）运行 `ClipboardTest`（前台原生读取 vs 外部应用前台时 UID 2000 Shizuku 读取、10000 字符截断、非文本 URI 拒绝、锁屏拒绝、空返回报错 `CLIPBOARD_UNAVAILABLE`）与 `MediaReadTest` / `MediaContentTest`（合成 PNG/HEIC/MP4 经真实 `MediaStore` 与 MCP 逐字节比对、大小上限与超限拒绝、MIME 校验及两级暂停/取消中断）。不同厂商 ROM 的剪贴板 Binder 行为存在差异，遇到未识别系统契约时默认保守返回不可用。
- **复合手势、批量编排与精简查询（`0.3.1-pre.2` – `0.4.0`）**：Bridge 单测、Android JVM 单测与模拟器测试覆盖 `phone_gesture` 连续拖动/多段路径/双指缩放与取消抬指、`phone_batch` 1–8 步顺序/并行只读与 10 MiB 体积上限、`compact: true` 精简返回，以及 `target` + `waitMs` 控件等待。
- **应用授权模式、Shizuku 复用与近期修复（`0.3.1-pre.3` – `0.4.0`）**：`Checks` run `50073518312` 全部 7 个 job 通过，API 35/36/36.1 覆盖白名单/黑名单/YOLO 切换、系统设置返回刷新及 API 35 连续调用通知可见性；API 35 额外覆盖 Shizuku 共享辅助进程 15 秒空闲退出、解绑清理及上滑解锁后的 Shizuku 键盘复核。
