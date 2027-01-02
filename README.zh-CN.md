<div align="center">

<img src="docs/assets/logo.svg" width="84" alt="Android Phone Bridge Logo" />

# Android Phone Bridge

**让 Claude Code、Cursor 或你的本地模型通过 Wi-Fi / 4G / 5G 读取与操作 Android 11+ 手机——无需 Root、无需第三方云中转，仅能访问你授权的应用与工具**

**简体中文** | [English](README.md)

[![Release](https://img.shields.io/github/v/release/hsd221/android-phone-bridge?style=flat-square&label=Release)](https://github.com/hsd221/android-phone-bridge/releases/latest)
[![npm](https://img.shields.io/npm/v/android-phone-bridge?style=flat-square&label=npm)](https://www.npmjs.com/package/android-phone-bridge)
[![CI](https://img.shields.io/github/actions/workflow/status/hsd221/android-phone-bridge/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/hsd221/android-phone-bridge/actions)
[![Android](https://img.shields.io/badge/Android-11%2B%20(API%2030%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/hsd221/android-phone-bridge/releases/latest)
[![License](https://img.shields.io/github/license/hsd221/android-phone-bridge?style=flat-square)](LICENSE)
[![Glama](https://glama.ai/mcp/servers/hsd221/android-phone-bridge/badges/score.svg)](https://glama.ai/mcp/servers/hsd221/android-phone-bridge)

[**下载 APK**](https://github.com/hsd221/android-phone-bridge/releases/latest) · [**快速开始**](#快速开始) · [效果演示](#效果演示) · [实测对比](#实测对比) · [配对与界面](#配对与界面) · [架构与原理](#架构与原理) · [工具能力](#mcp-工具能力) · [文档导航](#文档导航)

</div>

---

## 效果演示

<div align="center">
  <!-- 若需替换为更高清的 MP4 视频，在 GitHub 网页编辑框直接拖入 .mp4 即可自动生成播放器 -->
  <img src="docs/assets/demo-workflow-zh.gif" alt="Android Phone Bridge 演示：6 步顺序 phone_batch、跨应用 3 路并行读取，以及手机端白名单拦截与一键急停" width="780" />
  <p><sub>▲ 模拟器实录：单次 6 步 <code>phone_batch</code> 顺序操作、跨通知 / 媒体 / 控件树的 3 路并行读取，以及手机端白名单拦截与一键暂停全部</sub></p>
  <p><a href="https://www.bilibili.com/video/BV15AUSzNEFL/"><b>▶ 在 B 站观看完整宣传片</b></a></p>
</div>

> [!TIP]
> 手机作为客户端**主动出站**连接 Bridge，无需内网穿透；除基础状态查询外，所有应用与工具默认关闭、需你手动放行，通知栏可随时查看 AI 正在执行什么操作，也能一键暂停操作或暂停全部。

---

## 为什么用 Android Phone Bridge

平时用电脑上的 Claude Code、Cursor 或桌面 Agent，想让它看一眼手机里的页面或消息，传统做法只能手动截屏、发微信传到电脑、找路径再喂给模型；想在出门时让 AI 帮你操作手机，系统自带助手往往绑定厂商云端与固定白名单，既换不了本地模型，也接不进自己的工作流。

开启 Android Phone Bridge 后，直接对电脑上的 Agent 说一句“看一下我手机”，它就能自行读屏、翻页或按需截图；人在外地用 4G/5G，一样能连回家里自建的 Bridge 与本地私有大模型。

| 维度 | 传统 ADB + MCP | 纯视觉截屏 Agent | 手机自带 AI | Android Phone Bridge |
| :--- | :--- | :--- | :--- | :--- |
| **网络与场景** | 依赖 USB 数据线或同一局域网，外出需配内网穿透 | 多数需局域网调试或桌面端伴随转发 | 仅限本机在线调用 | **蜂窝流量 / Wi-Fi 主动出站直连**，出门也能连家里 Agent |
| **Token 与速度** | 需自行拼装命令与截图 | 每步传高分辨率截图，耗时且费 Token | 黑盒调度 | **无障碍控件树 + `compact` 精简 + 8 步批量调用**，在 [75 题实测](#实测对比) 中用时、Token 与成本最低 |
| **隐私与模型** | 取决于外围脚本 | 图片普遍送往云端视觉模型 | 绑定厂商云端与默认模型 | **全自托管，可接本地私有模型**，Bridge 不落盘屏幕与输入 |
| **安全边界** | 打开调试即交出整机控制权 | 依赖应用自身防误触 | 由厂商策略决定 | **仅限手动授权的应用与工具、白/黑名单读写分离、密码输入保护、通知栏实时查看与急停** |

### 实测对比

在 **75 道完全配对题目**（AndroidWorld `seed=30` 共 45 题、AndroidLab 共 30 题，合计 300 轮）中，对比 **Android Phone Bridge `v0.4.1`**、ADB、`mobile-mcp` `v1.0.23` 与 `arc-mcp` `v1.14.0`：

- **双基准汇总（75 题）**：用时 **`71.2s`**（最低） · Token **`329,425`**（最低） · 成本 **`$0.3939`**（最低） · 成功率 `48.0%`（36/75；*ADB 41.3%、`mobile-mcp` 50.7%、`arc-mcp` 52.0%*）
- **AndroidLab（30 题）**：成功率 **`56.7%`**（17/30，**#1**） · 用时 `68.2s` · Token **`265,132`**
- **AndroidWorld（45 题）**：成功率 `42.2%`（19/45） · 用时 **`71.3s`** · Token **`347,804`**

<div align="center">
  <img src="docs/assets/Benchmark-MCP-ZH.png" alt="75 题双基准配对实测对比：Android Phone Bridge v0.4.1、ADB、mobile-mcp v1.0.23 与 arc-mcp v1.14.0" width="780" />
  <p><sub>▲ 环境：<code>deepseek-flash</code> / <code>dsh 0.3.0-rc.3</code>，上限 30 步 / 420s，<code>arc-mcp</code> 禁用非 UI 快捷工具；成本按谷时单价（命中 $0.003 / 未命中 $0.15 / 输出 $0.60 per 1M tokens）。成功率越高越优，其余越低越优。</sub></p>
</div>

---

## 快速开始

### 1. 启动 Bridge 并生成配对码

**最快试跑：`npx`（Node.js 22+，无需 clone、手动下载或 Docker）**：

```sh
npx -y android-phone-bridge init --config bridge.config.json --public-url http://<局域网IP>:8787 --host 0.0.0.0 --allow-insecure-lan
npx -y android-phone-bridge serve --config bridge.config.json
# 在第二个终端生成二维码与一次性配对码
npx -y android-phone-bridge pair --config bridge.config.json
```

**Docker Compose（GHCR 预构建镜像，公网 HTTPS 长期部署）**：

```sh
git clone https://github.com/hsd221/android-phone-bridge.git && cd android-phone-bridge
cp .env.example .env
# 编辑 .env：将 BRIDGE_PUBLIC_URL 设为手机可访问的 HTTPS 地址，
# 并设置 PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:latest
docker compose pull && docker compose up -d --no-build
docker compose exec bridge node /app/dist/cli.js pair
```

<details>
<summary>其他部署方式：单文件程序（无需 Node.js / Docker）/ 本地 Docker 构建 / 源码</summary>

- **单文件程序**（无需 Docker、Node.js 或域名）：从 [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases/latest) 下载 `phone-bridge-<版本>-linux-x64`、`linux-arm64` 或 `windows-x64.exe` 并对照页面显示的 SHA-256 摘要校验，Linux 需先添加可执行权限 `chmod +x`：
  ```sh
  ./phone-bridge init --config bridge.config.json --public-url http://<局域网IP>:8787 --host 0.0.0.0 --allow-insecure-lan
  ./phone-bridge serve --config bridge.config.json
  # 在第二个终端生成二维码与一次性配对码
  ./phone-bridge pair --config bridge.config.json
  ```
- **本地 Docker 源码构建**：编辑 `.env` 中的 `BRIDGE_PUBLIC_URL` 后执行 `docker compose up -d --build`。
- **源码运行**（`npm ci && npm run build`）：
  ```sh
  node dist/cli.js init --config bridge.config.json --public-url https://phone-bridge.example.com
  node dist/cli.js serve --config bridge.config.json
  # 在另一终端生成二维码与一次性配对码
  node dist/cli.js pair --config bridge.config.json
  ```
- HTTPS 反向代理、systemd、离线容器归档与局域网 Docker 配置见 [部署指南](docs/DEPLOYMENT.md)。

</details>

### 2. 安装 APK 并配对授权

1. 从 [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases/latest) 下载 `phone-bridge-<版本>.apk` 并核对页面显示的 SHA-256 摘要，安装至 Android 11+ 设备。
   > **从 v0.4.0 之前版本升级？** 因签名密钥变更，需先卸载旧版 APK 再安装（`v0.4.0` → `v0.4.1` 可直接覆盖升级）。
2. 首次打开或免责声明更新时，请先阅读声明，等待 3 秒后点击 **同意并继续**；若安装包包含可选崩溃上报（Google Firebase Crashlytics，默认关闭且不初始化），按需选择是否开启，之后可随时在 **设置** 中修改（详见[隐私与可选崩溃上报](#隐私与可选崩溃上报)）。随后在 **连接** 页扫码配对，或手动输入 Bridge 地址与配对码。走局域网 HTTP 试跑时需先打开 **允许本地 HTTP 连接**。
3. 在 **设置** 与 **访问** 页开启无障碍服务、后台保活、所需工具开关和目标应用权限，初次测试建议先只放行计算器等单个应用。

> [!NOTE]
> Android 13+ 或部分国产系统安装侧载 APK 后，无障碍开关会被系统置灰提示“受限制的设置”。请先进入系统 **应用信息 → 右上角 ⋮ → 允许受限制的设置**，再返回开启无障碍并放行自启动与电池限制。

### 3. 接入 MCP 客户端

从 `bridge.config.json` 读取 `harnessToken`。Docker Compose 部署可执行 `docker compose exec bridge cat /data/bridge.config.json` 查看。

```json
{
  "mcpServers": {
    "phone": {
      "url": "https://phone-bridge.example.com/mcp",
      "headers": {
        "Authorization": "Bearer <harnessToken>"
      }
    }
  }
}
```

> 支持 Streamable HTTP 的客户端（如 Cursor、Claude Code、VS Code）可直接使用上方配置，局域网试跑将地址改为 `http://<局域网IP>:8787/mcp`。仅支持本地 `stdio` 的客户端（如 Claude Desktop）可使用 `npx -y android-phone-bridge mcp --config ...`、`phone-bridge mcp --config ...`、`node /path/to/dist/cli.js mcp --config ...` 或 `docker compose exec -T bridge node /app/dist/cli.js mcp`，详见 [部署指南](docs/DEPLOYMENT.md)。

---

## 配对与界面

<table>
  <tr>
    <td width="52%" align="center">
      <img src="docs/assets/pair-terminal-qr.png" alt="终端生成配对二维码" width="100%" />
    </td>
    <td width="48%" valign="middle">
      <h3>终端扫码，一分钟完成绑定</h3>
      <ol>
        <li><b>生成配对码</b>：在电脑或服务器运行 <code>pair</code>，输出 5 分钟单次有效的 64-bit 熵配对码与终端二维码。</li>
        <li><b>手机扫码确认</b>：打开 App 的 <b>连接 → 扫码配对</b>，核对 Bridge 地址后一键填入并连接（亦支持手动输入）。</li>
        <li><b>硬件级凭证隔离</b>：手机端通过 Android Keystore（AES-GCM）加密存储长期令牌，Bridge 端仅保存 SHA-256 散列。</li>
      </ol>
    </td>
  </tr>
</table>

<p align="center"><b>原生 Kotlin 界面（自动跟随系统浅色 / 深色模式）</b></p>

<table align="center">
  <tr>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-connection-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-connection-light.png" />
        <img src="docs/assets/ui-connection-light.png" width="175" alt="连接页" />
      </picture>
      <br /><sub><b>连接</b><br/>扫码配对与状态</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-access-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-access-light.png" />
        <img src="docs/assets/ui-access-light.png" width="175" alt="访问控制页" />
      </picture>
      <br /><sub><b>访问</b><br/>两级暂停与工具开关</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-apps-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-apps-light.png" />
        <img src="docs/assets/ui-apps-light.png" width="175" alt="应用权限页" />
      </picture>
      <br /><sub><b>应用权限</b><br/>白名单 / 黑名单 / YOLO</sub>
    </td>
    <td align="center">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/assets/ui-settings-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="docs/assets/ui-settings-light.png" />
        <img src="docs/assets/ui-settings-light.png" width="175" alt="设置页" />
      </picture>
      <br /><sub><b>设置</b><br/>系统授权与实时胶囊</sub>
    </td>
  </tr>
</table>

---

## 架构与原理

```mermaid
flowchart LR
    Agent["AI Agent / Harness"] -- "MCP (Streamable HTTP / stdio)" --> Bridge["Bridge 服务 (Node.js 22+)"]
    Phone["Android 手机端 (Kotlin / API 30+)"] -- "WSS 主动出站长连接" --> Bridge
    Phone --> Gate["权限门禁与安全边界"]
    Gate --> A11y["无障碍服务 / 系统 API"]
    Gate -. "可选非 Root 增强" .-> Shizuku["Shizuku (shell UID 2000)"]
```

- **手机只作“眼睛与双手”**：推理与决策留在外部 Agent Harness；移动端按授权执行，支持人与 AI 协同操作。
- **未 Root 为主，可选 Shizuku 增强**：基础感知与触控依托 Android 无障碍与系统权限；授权非 Root **Shizuku（shell UID 2000）** 后可增强应用启动、本地解锁、坐标/按键输入及后台剪贴板读取，且不开放通用 Shell。
- **敏感窗口与防重放保护**：自动拦截桥自身界面、锁屏及未授权窗口（含输入法），对密码输入框脱敏并禁止填入；Bridge 不落盘屏幕、截图、定位或输入文本；断线后绝不自动重放副作用操作。

---

## MCP 工具能力

共暴露 **23 项 MCP 工具**，覆盖上下文感知、屏幕交互、文件传输、本地锁屏/解锁与批量编排：

- **状态与感知（10）**：`phone_status` · `phone_device_info` · `phone_apps` · `phone_ui` · `phone_screenshot` · `phone_notifications` · `phone_clipboard` · `phone_media` · `phone_media_read` · `phone_location`
- **交互与控制（10）**：`phone_open_app` · `phone_tap` · `phone_swipe` · `phone_gesture` · `phone_input` · `phone_back` · `phone_key` · `phone_set_clipboard` · `phone_lock` · `phone_unlock`
- **文件传输（2）**：`phone_file_list` · `phone_file_transfer`
- **批量编排（1）**：`phone_batch`（单次请求 1–8 步顺序执行或并行只读）

<details>
<summary>展开查看 23 项工具详情与实用特性</summary>

| 类别 | 工具名 | 核心能力 |
| :--- | :--- | :--- |
| **状态与感知** | `phone_status` | 连接状态、暂停标志、屏幕/解锁状态、逐项授权与 Bridge 版本（离线可查服务端） |
| | `phone_device_info` | 机型、Android 版本、安全补丁、电量、屏幕物理参数、语言与时区 |
| | `phone_apps` | 按名称或包名搜索已安装的可启动应用，支持分页与精简返回 |
| | `phone_ui` | 读取可见控件和选中、勾选状态，支持 `query`、`actionableOnly` 和 `waitMs`。用 `collapseContainers: true` 省略空布局容器，只需文字时用 `textOnly: true` |
| | `phone_screenshot` | 返回 PNG 或 JPEG 缩略图及 `scaleX` / `scaleY`。开启 `retryOnUiChange` 可在同一窗口变化时重拍一次 |
| | `phone_notifications` | 读取已授权应用的活动通知标题与正文摘要 |
| | `phone_clipboard` | 解锁状态下读取剪贴板文本（配合非 Root Shizuku 支持后台读取） |
| | `phone_media` | 按图片 / 视频 / 全部列出共享媒体元数据 |
| | `phone_media_read` | 按 `phone_media` 返回的 URI 读取图片或视频，可指定字节上限，图片超限可选缩略图 |
| | `phone_location` | 获取设备当前经纬度与精度（后台读取需“始终允许”定位） |
| **交互与控制** | `phone_open_app` | 启动已授权包名的应用 |
| | `phone_tap` | 通过 `nodeId`、唯一精确 `target` 或物理坐标点击 / 长按（50–2000 ms）。短按 `target` 可开启 `allowClickableParent` 点击最近的可点父级 |
| | `phone_swipe` | 物理坐标两点滑动 |
| | `phone_gesture` | 独立授权的连续手势：原地长按拖动（`holdMs`）、多段折线、双指缩放 |
| | `phone_input` | 向焦点、`nodeId` 或 `target` 控件输入文本（不自动提交） |
| | `phone_back` | 触发系统返回 |
| | `phone_key` | 独立授权发送 `HOME` / `BACK` / `ENTER` / `TAB` |
| | `phone_set_clipboard` | 替换设备文本剪贴板 |
| | `phone_lock` | 独立授权通过无障碍主动锁屏 |
| | `phone_unlock` | 独立授权且无参数（`{}`）唤醒并使用手机本地加密凭据解锁 |
| **文件传输** | `phone_file_list` | 按 `side` 分页列出手机或 Bridge 共享目录的内容 |
| | `phone_file_transfer` | 用 `direction`、`phonePath` 和 `bridgePath` 双向复制文件，保留同名文件 |
| **批量编排** | `phone_batch` | 1–8 步顺序执行（支持 `delayMs` 和步骤前置条件 `waitFor`，首错即停）或并行只读，不含嵌套、文件工具与锁屏/解锁 |

- `phone_status`、`phone_apps`、`phone_notifications`、`phone_media` 和 `phone_ui` 的 **MCP 单次和批量调用默认精简**。需要完整字段时传 `{"compact":false}`。应用列表默认每页 50 项，使用 `nextOffset` 翻页。
- **等待界面稳定**可用于 `phone_ui` 以及指定 `target` 的 `phone_tap` 和 `phone_input`。例如 `"waitMs": 3000, "waitForStableMs": 300` 表示最多等 3 秒，要求布局和状态连续稳定 300 毫秒。
- **调用提示**：通知栏支持展开查看近期摘要与目标区域，Android 16+ 可按需开启标准 Live Updates 实时胶囊。

</details>

### 传文件和图片

在手机 **访问 → 文件传输** 中选择一个专用文件夹，按需开启列表和传输工具。在 Bridge 配置中设置 `transferDir` 指向另一个专用目录并重启服务。两端路径都相对各自的共享目录，目标目录需已存在。参见[配置说明](docs/DEPLOYMENT.md#文件传输与图片大小)和[参数示例](docs/PROTOCOL.md#文件与图片传输)。

用 `maxBytes` 指定本次图片的字节上限。需要预览大图时，添加 `"onOversize": "thumbnail"`，手机会在发送前生成符合上限的 JPEG 缩略图。未超限时保留原图。

---

## 文档导航

> [!IMPORTANT]
> 仓库 CI 已验证 Ubuntu / Windows Bridge 测试、Docker 冒烟与 AOSP 模拟器（API 35 / 36 / 36.1）；不同厂商定制 ROM 的后台策略与锁屏兼容性建议按 [TESTING.md](docs/TESTING.md) 进行实机验收。

| 文档 | 内容摘要 |
| :--- | :--- |
| [部署与使用指南 (DEPLOYMENT.md)](docs/DEPLOYMENT.md) | Docker / 单文件 / 源码部署、扫码配对、Caddy 反代、systemd 与凭证撤销 |
| [通信协议规范 (PROTOCOL.md)](docs/PROTOCOL.md) | WebSocket 握手、23 项工具参数与坐标换算、批量调用与错误码表 |
| [技术实现与架构设计 (IMPLEMENTATION.md)](docs/IMPLEMENTATION.md) | 模块职责、出站中继、双重凭证隔离、无障碍多窗口校验、Shizuku 与本地解锁 |
| [Android 界面与组件 (ANDROID-UI.md)](docs/ANDROID-UI.md) | 四页分工、黑白名单 / YOLO 权限模式、调用状态提示、语言资源与自动更新 |
| [测试与设备验收记录 (TESTING.md)](docs/TESTING.md) | 自动化检查命令、AOSP 模拟器闭环、CI 矩阵与实体真机 10 步验收 |
| [更新日志 (CHANGELOG.zh-CN.md)](CHANGELOG.zh-CN.md) | 版本发布历史与面向用户的变更汇总（[English](CHANGELOG.md)） |
| [参与贡献指南 (CONTRIBUTING.zh-CN.md)](CONTRIBUTING.zh-CN.md) | 本地开发环境、校验命令、安全设计边界与 PR 规范（[English](CONTRIBUTING.md)） |
| [安全策略 (SECURITY.zh-CN.md)](SECURITY.zh-CN.md) | 安全基线说明与私密漏洞披露渠道（[English](SECURITY.md)） |

---

## 隐私与可选崩溃上报

控制流量、屏幕内容、截图、剪贴板、通知、定位和输入数据都只走你自建的 Bridge，不会经过 Firebase 或任何第三方云中转。

- **发往 Google，而非你的 Bridge**：可选崩溃上报使用 **Google Firebase Crashlytics**（不含 Firebase Analytics 与 `AD_ID`），开启后会向 Google 发送闪退/ANR 与基础会话报告（无崩溃时也会上报基础会话）。应用不会主动附带用户内容、Bridge 地址或凭据，但意外崩溃自带的错误文字会按原样发送；受网络环境限制，可能无法正常上报。
- **默认关闭且不初始化**：已设为 `firebase_crashlytics_collection_enabled=false` 并移除 `FirebaseInitProvider`，仅在你明确同意后才会在主进程初始化（首次启动时会询问）。之后可随时在 **设置** 中开关；关闭会停止后续上传、删除手机上尚未发出的报告，且下次启动不再初始化，但不会删除已上传到 Google 的报告。
- **按构建配置决定**：官方 Release 仅在构建时提供 `google-services.json`（可选 CI Secret `GOOGLE_SERVICES_JSON_BASE64`）才会包含 Crashlytics。如果你介意手机里有 Firebase 组件，可以直接从源码自行构建——不放 `google-services.json`（仓库默认）或加上 `-PdisableFirebase=true`，构建会跳过 Firebase 插件与依赖，产物不会包含任何 Firebase SDK 代码，也不会弹出询问或显示相关设置项。

具体上报字段、保留时长与隐私说明见 [SECURITY.zh-CN.md](SECURITY.zh-CN.md)。

---

## 免责声明

本项目（含 Bridge、Android 客户端及相关文档与发布包）仅作为连接工具，按“现状”提供；开发者不托管、不控制你所连接的 Bridge 或 AI 服务。配对后，来自它们的请求仅可在你授权的范围内读取信息、操作手机。AI 可能误解指令、误发消息、误删文件或执行非预期操作，从而导致隐私泄露、数据丢失或财产损失。

请仅连接可信的 Bridge，并按需授予最小权限。请仅在本人或已获明确授权的设备上合法使用本项目，遵守当地法律法规及目标应用的服务条款，不得用于未授权访问、骚扰、欺诈或其他违法违规用途。发现异常时，可随时在通知栏或 **访问** 页暂停全部访问。

开发者不保证本项目持续可用、无错误或兼容所有系统与应用。下载、安装、部署或使用本项目及其授权操作产生的一切直接或间接后果与损失（包括隐私泄露、数据丢失、财产损失、设备异常、第三方服务限制或账号封禁等），均由你自行承担。在适用法律允许的最大范围内，开发者不提供任何明示或默示担保，也不承担任何责任。

使用本项目即表示你已阅读、理解并同意上述内容及责任划分；如不同意，请停止使用并删除或卸载相关组件。

---

<div align="center">

基于 [Apache License 2.0](LICENSE) 开源 · 收录于 [Awesome AI Agents (Emerging)](https://github.com/NipunaRanasinghe/awesome-ai-agents/blob/main/EMERGING.md) · [更新日志](CHANGELOG.zh-CN.md) · [参与贡献](CONTRIBUTING.zh-CN.md) · [安全策略](SECURITY.zh-CN.md) · 若这个项目对你有帮助，欢迎 Star 支持

</div>
