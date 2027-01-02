[English](CHANGELOG.md) | **简体中文**

# 更新日志

本文件记录 Android Phone Bridge 面向用户的主要版本变更。

## [0.4.2-pre.3] - 2027-01-02

### 新增
- **可选 Firebase Crashlytics 崩溃上报（默认关闭）**：包含 Firebase 配置的构建在用户明确开启前保持关闭且不初始化；首次启动确认免责声明后提供对称二选一弹窗，也可随时在“设置”中切换。报告发往 Google（而非自建 Bridge），包含崩溃/ANR 堆栈、错误类型与提示文字（意外崩溃自带文字按原样发送）、基础会话信息、设备与系统信息、应用版本及随机安装编号；不引入 Analytics 或 `AD_ID`，不主动附带工具报错、屏幕内容或凭据；关闭后停止自动上报并删除本地未发出报告，但不撤回已发送给 Google 的报告（通常保留约 90 天）。源码构建在无 `google-services.json` 或传 `-PdisableFirebase=true` 时编译零依赖空实现。

### 调整与优化
- **依赖更新**：将 `ws` 从 `8.23.0` 升级至 `8.23.4`。

### 修复
- **ColorOS 密码解锁界面识别与唤起**：新增 ColorOS `pwd_input_layout` 密码解锁配置，按配置配对校验容器与输入框并限定密码节点消歧范围（AOSP `pinEntry`/`passwordEntry` 重复节点仍 fail-closed）；新增 Shizuku `revealBouncer` 唤起流程（`collapsePanels` 及 `cmd statusbar collapse` 回退、等待稳定与按屏幕尺寸上滑，保留无障碍回退），并在严格信任与遮挡校验下使用 Shizuku 按键事件输入和确认密码（无障碍在 ColorOS 密码输入场景下 fail-closed）；解锁诊断新增固定 `reveal` 字段（`none`/`accessibility`/`shizuku`/`shizuku_failed`）。

### 文档
- 完善双语 README、安全策略、Android 界面与实现文档中的可选 Firebase Crashlytics 披露说明（明确接收方为 Google、基础会话/FID/服务数据范围、撤回同意边界、保留期限、源码构建跳过方式，以及中文 README 的网络环境限制提示），并同步 ColorOS 解锁协议与实现文档。

## [0.4.2-pre.2] - 2027-01-01

### 新增
- **Tailscale 专用部署的可选 `trustTailnet` 对端白名单模式**：支持配置 `trustTailnet: true` 与明确的 `trustTailnetPeers` 列表（或使用 `phone-bridge init --trust-tailnet --trust-tailnet-peer <IP>`），仅允许白名单内的 Tailscale 对端免令牌调用 `/api/call` 与 `/mcp`。

### 调整与优化
- **尾网访问边界与地址校验**：启用 `trustTailnet` 时，HTTP 与 WebSocket 升级均会以 `403` 拒绝非回环且非 tailnet 来源（`/admin/*` 仍强制要求令牌，设备凭证校验失败返回 `401`）；统一规范化 IPv6 与 IPv4 映射 IPv6 地址，拒绝 CIDR 网段、带前导零的 IPv4 与 `%接口名` 作用域后缀，排除回环与已知的 Bridge 本机地址，禁止与 `behindProxy` 同时启用，并在本机网卡枚举受限时回退为要求令牌（同时发出警告）。

### 文档
- 新增双语 `trustTailnet` 部署说明（涵盖对端白名单、Tailscale ACL 纵深防御与 Termux/Android VPN 接口限制）；将双语 README 中的演示动图替换为中英文三幕工作流展示 GIF。

## [0.4.2-pre.1] - 2026-12-28

### 新增
- **仅启动时更新提醒、跳过版本与双语 Markdown 更新日志**：改为仅在应用启动时自动检查更新（取消切回前台时的重复检查，保留手动检查与下载）；新增本机生效的“此版本不再提醒”选项；弹窗与设置页改为按应用语言渲染对应 Markdown 发布说明（设置页默认预览 4 行，支持展开和收起），并随应用附带 CommonMark 许可文本。
- **免责声明与高风险模式延迟确认**：首次启动或免责声明正文更新后显示免责声明，需等待 3 秒后才能点击“同意并继续”（设置页底部保留随时可查看入口）；切换到黑名单或 YOLO 模式时新增责任说明与 3 秒延迟确认（切回白名单仍立即生效）；更新与配对后通知提示会延后至免责声明确认后显示。
- **界面稳定性等待与选择状态**：`phone_ui` 新增返回 `selected`、`checkable`、`checked` 与 `partiallyChecked`（Android 16 起支持部分勾选），并新增可选 `collapseContainers: true` 以省去无语义的常见布局容器且不占 `maxNodes` 名额；`phone_ui` 以及指定 `target` 的 `phone_tap` / `phone_input` 新增 `waitForStableMs`（1–4999 毫秒，须小于 `waitMs`）等待位置与状态连续稳定（超时未稳定返回 `UI_UNSTABLE`）。
- **顺序批次条件等待（`waitFor`）**：`phone_batch` 顺序步骤支持在 `args` 外指定 `waitFor`，在 `delayMs` 之后、步骤派发前核验已授权界面条件；条件未满足时停止该步及后续步骤并返回已完成结果。
- **可选可点击父级短按与瞬时截图重试**：指定 `target` 且 `durationMs` 小于 500 的 `phone_tap` 新增 `allowClickableParent: true`，在节点自身不可点击时向上查找同一应用和窗口内最近的可点击容器；`phone_screenshot` 新增 `retryOnUiChange: true`，在同一已授权窗口发生瞬时变化时丢弃首帧并在 600 毫秒后重试一次。

### 调整与优化
- **兼容性**：使用新增的界面等待、容器折叠、可点击父级短按、截图重试、`waitFor` 条件等待、选择状态或结构化无障碍原因需同时更新 Bridge 与手机端 APK；原有配置与配对数据可继续使用。

### 修复
- **区分无障碍未开启与已断开**：设置页与 `phone_status`（`compact: false`）分别报告系统开关、实际连接与 `accessibility.state`；服务解绑时终止在途调用；兼容调用方（MCP 默认启用，直连可传请求头 `X-Phone-Bridge-Error-Reason: 1`）在单次与批量 `ACCESSIBILITY_UNAVAILABLE` 错误中可获取 `error.reason`。
- **缩短实时胶囊文案**：缩短打开应用与截图时的实时胶囊提示文字，通知详情中仍保留完整调用信息。
- **Android 16 以下兼容性**：将无障碍三态勾选常量访问限制在 Android 16 及以上，避免低版本触发兼容性问题。
- **拒绝超范围 JSON 数字**：在手机端转换有界参数前拒绝超范围 JSON 数字。

### 文档
- 优化双语 README 引导流程并补充免责声明章节、npm / `npx` 快速开始与徽章、75 题双基准对比图表、演示视频链接及 Awesome AI Agents 徽章；同步更新界面、实现、协议与工具提示文档。

## [0.4.1] - 2026-12-22

### 新增
- **共享目录文件传输（新增 2 项 MCP 工具，总数增至 23 项）**：
  - `phone_file_list`：独立授权，按 `side`（`phone` / `bridge`）分页浏览各自共享目录。
  - `phone_file_transfer`：独立授权，基于分块 WebSocket 二进制传输在两端共享目录间双向复制（`phone_to_bridge` / `bridge_to_phone`），拒绝覆盖已有文件、不做自动重试且不参与 `phone_batch`。
- **Bridge 配置与手机端目录选择**：新增可选配置项 `transferDir`、`maxFileBytes`（默认 64 MiB）与 `defaultImageBytes`；手机端 **访问 → 文件传输** 支持选择专用共享文件夹及撤销授权。
- **图片大小上限与手机端缩略图**：为 `phone_media_read` 图片、`phone_screenshot` 与 `phone_to_bridge` 传输新增 `maxBytes`（内联上限 1 字节–8 MiB；默认媒体读取 1 MiB、截图 6 MiB）、`onOversize: "thumbnail"` 及 `thumbnailMaxDimension`（1–2048 像素，默认 1024），超限时由手机生成符合上限的 JPEG 预览且不改动原文件。
- **按需返回屏幕文本（`textOnly`）**：`phone_ui`（单次与 `phone_batch`）支持 `textOnly`，在不改动手机协议的前提下返回去重可见文本、密码脱敏、耗时与截断元信息。

### 调整与优化
- **MCP 默认精简返回与工具发现优化**：高频读取工具默认返回精简结果（直连或需要完整字段/授权/版本信息时显式传 `compact: false`）；精简冗余工具发现注解，将图片大小预算交由运行中的 Bridge 决定，并补充参数说明引导精简读取与合法调用。
- **Bridge 校验器复用**：复用请求与单连接 WebSocket 回执校验器，同时保留每条连接独立的设备身份校验。
- **兼容性**：使用新文件工具、缩略图选项或截图字节限制需同时更新 Bridge 与手机端 APK；原有配置与配对数据可继续使用。

### 修复
- **精简 MCP 参数错误反馈**：派发前返回基于 1 的简洁参数修正提示，不再回显正则、输入键名或完整批量工具列表。
- **输入说明与诊断信息**：完善工具输入说明，补充操作路径、媒体大小与 UI 截断原因回报，并统一英文媒体大小错误的字节单位。

### 文档
- 双语 README 新增 Glama MCP 评分徽章，并补充文件传输、图片大小、默认精简返回与 `textOnly` 说明。

## [0.4.0] - 2026-12-19

### 新增
- **扫码配对**：`pair` 命令支持终端黑白二维码输出，手机“连接”页新增基于 Camera2 与 ZXing 的本地扫码，同时保留手动输入配对码。
- **容器与单文件分发**：新增非 Root 只读 Docker Compose 部署、`ghcr.io` 多架构镜像、离线容器归档包 `phone-bridge-container.tar`，以及 Linux x64/arm64 和 Windows x64 单文件程序。
- **4 项 MCP 工具**（工具总数增至 21 项）：
  - `phone_lock`：独立授权的主动锁屏工具，通过无障碍锁屏且不唤醒已锁设备。
  - `phone_media_read`：独立授权的有界媒体读取，按 `phone_media` URI 读取并返回 MCP 图像或二进制资源，默认上限 1 MiB、最大 4 MiB。
  - `phone_gesture`：独立授权的复合手势，支持原地长按拖动、多段折线与双指缩放。
  - `phone_batch`：单次请求执行 1–8 步，支持遇错即停的顺序执行与不重复读工具的并行执行。
- **应用授权模式与隐藏应用**：在默认 **白名单** 外新增 **黑名单** 与 **YOLO** 模式，支持手动加包名及非 Root Shizuku 隐藏应用发现；`phone_status` 同步返回 `appMode`。
- **精简查询与控件等待**：为状态、应用、通知、媒体与读屏工具新增 `compact: true`；`phone_apps` 支持搜索与分页；`phone_ui`、`phone_tap`、`phone_input` 支持 `actionableOnly`、`target` 与 `waitMs`。

### 调整与优化
- **Shizuku 辅助进程复用**：输入、启动应用、后台剪贴板读取与应用目录查询共享同一非 Root 辅助进程并在空闲 15 秒后退出，本地解锁服务继续独立隔离。
- **工具调用状态提示**：连续调用复用同一条通知并节流合并更新，结束后保留 5 秒，展示目标应用与屏幕操作区域，展开可看最近 3 条摘要，并支持 Android 16+ 实时胶囊。
- **校验与扫描优化**：对齐 Android 与 Bridge 两端 UTF-16 长度和空白输入校验，在单次 UI 遍历中复用应用授权判断。

### 修复
- **后台剪贴板**：被系统拒读或为空时统一报 `CLIPBOARD_UNAVAILABLE`，并支持授权后的非 Root Shizuku 后台读取。
- **Shizuku 清理与解锁核验**：修复解绑或取消时的进程清理；允许在上滑后无障碍缺失时由 Shizuku 独立核验系统锁屏键盘。
- **API 35 通知可见性**：切换回活跃调用时取消旧摘要定时器，避免连续调用期间通知被提前隐藏。

### 文档与开源协议
- 新增 [Apache License 2.0](LICENSE) 开源协议，重写图文双语 README，补全全套英文文档、贡献指南、安全策略及 Issue / PR 模板。

## [0.3.0] - 2026-11-04

### 新增
- `phone_key` 支持独立授权发送 `HOME`、`BACK`、`ENTER`、`TAB`，按实际前台处理系统弹窗并校验全部可见窗口。
- `phone_tap` 新增 `durationMs`，支持节点与坐标长按。
- `phone_screenshot` 返回 `scaleX`、`scaleY` 缩放比例。
- `phone_status` 返回 Bridge 版本、协议及支持工具清单，手机离线时仍可查询服务端信息。
- 细分 `TOOL_NOT_SUPPORTED_BY_BRIDGE`、`BRIDGE_AUTH_FAILED`、`BRIDGE_ACCESS_DENIED` 与 `BRIDGE_PROTOCOL_ERROR` 错误码。
- 正式采用非调试签名 Release APK 构建并保持升级签名连续性。

### 修复
- 修复 `phone_ui` 不可见父容器截断可见子控件的问题，并暴露 `longClickable`。
