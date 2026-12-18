[English](CHANGELOG.md) | **简体中文**

# 更新日志

本文件记录 Android Phone Bridge 面向用户的主要版本变更。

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
