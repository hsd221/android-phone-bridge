# 部署与使用指南

本文档介绍如何完整部署 Android Phone Bridge，包括 Bridge 桥接服务的启动、手机端 APK 的配置与配对，以及如何将服务接入主流 AI Agent（如 Claude Desktop 或各类自建 Harness）。

---

## 整体拓扑

系统的整体调用关系如下：

```
[ AI Agent / Harness ]
         │ (MCP 协议：Streamable HTTP 或 stdio)
         ▼
[ Bridge 桥接服务 ] (运行在电脑或服务器上，容器或独立程序)
         ▲
         │ (安全 WebSocket：HTTPS/WSS，手机主动出站)
[ Android 手机 (APK) ] (Android 11+，无障碍服务 + 前台服务保活)
```

- **Bridge**：负责管理一次性配对码、保存设备身份散列，并将手机工具包装成标准的 MCP 接口。
- **Android APK**：主动向 Bridge 建立 WebSocket 长连接，执行来自 Agent 的请求，并负责本地的权限过滤与随时暂停。

---

## 第一步：运行 Bridge 桥接服务

可以使用 Docker Compose、单文件程序或源码运行。三种方式提供相同的 `pair`、`status`、`revoke` 和 `mcp` 命令；配置与设备身份保存在程序外部，升级时保留这些文件。

### 方式一：Docker Compose

安装 Docker Engine 和 Compose 插件，下载本仓库，复制配置模板：

```sh
cp .env.example .env
```

把 `.env` 中的 `BRIDGE_PUBLIC_URL` 改为手机能够访问的 HTTPS 域名，例如 `https://phone-bridge.example.com`，并配置本文后面的 TLS 反向代理。然后运行：

```sh
docker compose up -d --build
docker compose ps
docker compose exec bridge node /app/dist/cli.js pair
```

镜像构建过程包含 Node.js 与依赖，宿主机无需安装 Node.js。当前 Compose 默认从源码构建；如使用 GHCR 上与版本匹配的预构建多架构镜像，可在 `.env` 中设置 `PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:<版本>`（正式版可用 `:latest`，预发布版使用对应版本号如 `0.3.1-pre.2`），执行 `docker compose pull` 后使用 `docker compose up -d --no-build`。

默认只把服务发布到宿主机的 `127.0.0.1:8787`，交由宿主机 HTTPS 反向代理访问。容器内监听 `0.0.0.0:8787`，`behindProxy: true` 明确允许这一内部明文连接，手机仍使用 HTTPS/WSS。它不自动提供证书或反向代理。反向代理若也在容器中，应加入同一 Docker 网络并使用 `bridge:8787`，同时保留原始 `Host` 与 WebSocket 升级头。

首次启动自动生成随机 Harness 令牌，配置和设备身份保存在命名卷 `bridge-data` 中的 `/data/bridge.config.json` 与 `/data/bridge-state.json`。容器使用非 Root 用户；重建或升级不会重新生成已有配置或身份。`.env` 的服务配置只在初始化时使用；之后修改卷中的配置并重启服务。备份和迁移时保存整个数据卷，不要把它提交到 Git 或放进镜像。`docker compose down` 保留数据卷，`docker compose down -v` 会删除它。

管理命令同样在容器内执行：

```sh
docker compose exec bridge node /app/dist/cli.js status
docker compose exec bridge node /app/dist/cli.js pair --qr
```

Harness 接入 HTTP MCP 时，在受保护的本地环境中读取数据卷配置里的 `harnessToken`，作为 `/mcp` 的 Bearer 令牌。只支持 stdio 的本机 Harness 可使用 `docker compose exec -T bridge node /app/dist/cli.js mcp`；`-T` 避免终端控制字符污染 MCP。

仅做局域网开发时，可以在首次启动前设置 `BRIDGE_PUBLIC_URL=http://电脑局域网IP:8787`、`BRIDGE_BIND_ADDRESS=电脑局域网IP` 和 `BRIDGE_ALLOW_INSECURE_LAN=true`，并在手机上单独允许 HTTP。不要把容器内部 IP、`0.0.0.0` 或 `127.0.0.1` 作为手机连接地址。

### 方式二：单文件可执行程序

如所选 [Release](https://github.com/hsd221/android-phone-bridge/releases) 附件提供 `phone-bridge-<版本>-linux-x64`、`linux-arm64` 或 `windows-x64.exe`，下载对应平台文件并核对 `SHA256SUMS`。旧版本可能只提供 APK。独立程序内嵌 Node.js，无需另外安装运行时；Linux 使用 glibc 环境（推荐 Ubuntu 24.04+），Windows 使用 Windows 11。

将程序放入专用目录。Linux 先执行 `chmod +x <文件名>`，然后可重命名为 `phone-bridge`：

```sh
./phone-bridge init --config bridge.config.json --public-url https://phone-bridge.example.com
./phone-bridge serve --config bridge.config.json
# 在另一个终端生成二维码
./phone-bridge pair --config bridge.config.json
```

Windows PowerShell 使用 `.\phone-bridge.exe`，其余参数相同。默认监听 `127.0.0.1:8787`，需要按本文配置 HTTPS 反向代理。配置和身份文件默认相对于配置文件所在目录，升级只替换可执行程序，保留数据文件。可用 `--version` 查询程序版本；`PHONE_BRIDGE_CONFIG` 可指定默认配置路径。

### 方式三：从源码运行

#### 环境准备

- **Node.js**：22.0.0 或更高版本。
- 操作系统：Ubuntu Linux（推荐 24.04+）或 Windows 11。

#### 编译与初始化
克隆本仓库后，在项目根目录下安装依赖并执行编译：

```sh
npm ci
npm run build
```

生成初始配置文件：

```sh
node dist/cli.js init --config bridge.config.json
```

> **说明**：`init` 命令会自动生成一个随机的高强度 Harness Bearer 令牌并写入 `bridge.config.json`。若该文件已存在，不会被覆盖。

#### 启动服务
在终端中启动 Bridge 服务：

```sh
node dist/cli.js serve --config bridge.config.json
```

默认情况下，服务会监听在 `127.0.0.1:8787`。请保持该进程持续运行。

### 生成二维码或手动配对码
打开另一个终端窗口，执行以下命令为手机生成一次性配对码：

```sh
node dist/cli.js pair --config bridge.config.json
```

交互式终端会输出黑白二维码、服务地址和 16 位字符（64-bit 熵）的大写十六进制配对码。手机可扫码填入，也可手动输入。

- 配对码**有效期为 5 分钟**，且**仅供单次使用**。
- 若超时或重新执行了 `pair` 命令，先前的配对码会自动失效。
- 输出被重定向时默认不画二维码；`--qr` 强制输出，`--no-qr` 仅输出文字，`--json` 输出机器可读的配对信息。二维码包含临时凭据，请勿公开截图或保存到共享日志。
- 扫码时应让完整二维码和四周白色留白同时可见；若终端窗口发生换行或截断，请扩大窗口或缩小终端字体，也可使用文字配对码。
- `serve` 不自动输出配对凭据，避免临时凭据进入服务日志。已有设备绑定时，`pair` 会明确报冲突，需先由用户解除旧设备。

你可以随时通过以下命令查看当前 Bridge 的连接状态：

```sh
node dist/cli.js status --config bridge.config.json
```

---

## 第二步：构建与配置手机端应用

### 1. 获取 APK
你可以直接从本仓库的 [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases) 下载 APK 和 `SHA256SUMS`。正式版提供 `phone-bridge-<版本>.apk`，用于调试与设备测试的 Debug 包可自行编译：

**自行编译环境要求**：
- JDK 17
- Android SDK Platform 36 及 Build Tools 35.0.0（配置好环境变量 `ANDROID_HOME`）

**编译命令**：
```sh
cd android
./gradlew :app:assembleDebug :demo:assembleDebug
# Windows PowerShell 环境请使用：
# .\gradlew.bat :app:assembleDebug :demo:assembleDebug
```

编译产物位于：
- 主应用 APK：`android/app/build/outputs/apk/debug/app-debug.apk`
- 独立测试应用 APK：`android/demo/build/outputs/apk/debug/demo-debug.apk`

发布构建使用 `./gradlew :app:lintRelease :app:assembleRelease`。通过安全环境变量提供 `PHONE_BRIDGE_KEYSTORE`（Keystore 的绝对路径）、`PHONE_BRIDGE_STORE_PASSWORD`、`PHONE_BRIDGE_KEY_ALIAS`、`PHONE_BRIDGE_KEY_PASSWORD` 后，产物为 `android/app/build/outputs/apk/release/app-release.apk`。未配置签名时只生成未签名包。签名文件和密码不提交到仓库；升级已有安装须使用原证书，并递增 `versionCode`。Release 构建不启用 Android 调试标志。

### 2. 安装与初次配对
1. 将下载的正式 APK 或自行构建的 APK 安装至手机（要求 Android 11 / API 30 及以上版本，无需 Root）。
2. 打开应用的“连接”页，点击“扫码配对”，按需授予相机权限并扫描终端二维码。核对服务地址后选择“填入配对信息”，再点击“配对并连接”。也可手动输入地址和一次性配对码；相机不可用或拒绝权限不会影响手动配对。HTTP 地址需另外手动开启“允许局域网 HTTP”。
3. 配对成功后，手机端会使用系统 Keystore 中的密钥加密身份凭据后保存在本机。只要网络连通，后续均会在后台自动重连，无需重复配对。

> **注意**：请勿将 `bridge.config.json` 中的 Harness 令牌输入手机，手机端使用独立的配对流程与设备凭证。

扫码在手机本地完成，相机帧不保存、不上传，不依赖 Google Play 服务或模型下载；离开扫码页就释放相机。扫码只填入地址和临时配对码，不更改工具或应用授权。

### 3. 权限与授权配置
为了保障设备安全，所有工具权限开关和应用访问在首次安装时**默认处于关闭状态**，需按需开启：

- **系统核心权限**（“设置”页查看状态并打开对应系统入口）：
  - **无障碍服务**：用于读取屏幕层级、定位控件、模拟点击和手势滑动。某些定制 ROM 可能需要先在“应用详情”中开启“允许受限制的设置”。
  - **位置权限**：若需要 Agent 获取设备定位，请授予精确位置权限，并在后台定位设置中选择“始终允许”。
  - **前台通知与后台保活**：允许应用常驻前台通知。建议在系统的电池优化中将本应用设为“不设限制”或“允许自启动”，避免被系统后台策略中止。
- **按应用授权**：
  - 在“访问 → 应用权限”搜索名称或包名。若打开键盘后出现 `APP_DENIED`，返回此页搜索“最近拦截”或“输入法”，按需开启读取或操作。还可在“设置”启用并授权非 Root Shizuku 补充列表。厂商仍可能隐藏部分应用，可用“添加包名”补充。
  - **白名单**为默认模式。可多选并批量授权。“一键全部开启”会同时开启全部工具和当前目录内所有应用的读取、操作权限，包含筛选外的应用。未列出和以后安装的应用仍默认禁止。
  - **黑名单**默认允许所有应用。可先选中敏感应用，点击“授权模式 → 黑名单”，勾选同时禁止已选应用，再确认切换。也可单独禁止读取或操作。两项都允许即可移出黑名单。
  - **YOLO** 允许读取和操作所有应用，包括黑名单内的应用。切回白名单或黑名单即可恢复各自的设置。
  - **风险提示** 黑名单和 YOLO 也覆盖隐藏和新装应用，可能暴露聊天、金融和通知内容。模式切换不改变工具开关、系统授权、独立解锁授权或暂停状态。桥自身界面和无法确认归属的窗口仍会被拦截。

#### 可选：手机本地解锁

1. 在手机上进入“访问 → 本地解锁设置”，选择与系统一致的数字 PIN、文字密码或图案，点击“保存到本机”。图案通过依次点选九宫格配置，跨过的中点会自动加入。此功能不会修改 Android 的锁屏方式。
2. 开启“允许远程请求解锁”，并开启 `phone_unlock` 工具和系统无障碍服务。开启全部工具不会开启解锁授权；保存或更换凭据会保留当前解锁授权状态；初始关闭时仍需手动开启。
3. Agent 可先调用 `phone_status` 查看 `screen` 状态，再以空参数 `{}` 调用 `phone_unlock`。**不要在聊天、MCP 参数或 Bridge 配置中填写锁屏凭据**。凭据在手机本地由 Android Keystore 加密保存，不参与网络协议，也不进入日志或系统备份。
4. 无密码锁屏或系统已信任的设备可不保存凭据，工具请求 Android 唤醒并消锁。配置了本地凭据时，手机直接唤醒并识别系统验证界面；没有显示验证键盘时，在确认的系统锁屏窗口内上滑一次。已有键盘或出现相交覆盖窗口时不会上滑，未识别键盘就不会输入凭据。唤醒窗口上的返回键和“取消本次解锁”可以停止本次请求。指纹、人脸、生物识别强制验证及未识别的厂商锁屏需要用户在手机上处理，不会尝试绕过。
5. 若一次本地输入未确认成功、被取消或连接中断，手机会持久阻止后续自动输入。手动解锁后检查配置，再在本地点击“检查后重新允许尝试”。不要让 Agent 自动重试。重启后的首次解锁需要手动完成。

解锁后，读屏、截图和各项操作仍按对应工具及应用授权执行。锁屏界面的内容不会向远端开放；删除本地凭据或解除配对会同时关闭解锁授权。不同厂商的锁屏可能隐藏无障碍节点，此时工具会提示手动解锁。

如需 Shizuku 增强，在“设置”页启动并授权非 Root Shizuku，再开启“Shizuku 增强”。可用时，本地解锁优先使用手机内的 shell 服务；未连接或输入前连接不可用时回退无障碍。开始凭据输入后若连接断开，立即停止并保留重试阻止，不会换一条路径重复输入。此模式仍需要系统无障碍服务负责唤醒和显示验证界面。

数字 PIN 既支持已识别的确认键，也支持符合已知 MIUI 自动确认布局的键盘。后者必须核对完整数字键及空输入状态，缺少确认键本身不足以允许输入；无法确认时仍提示手动解锁。

失败时可通过 `phone_status.unlock.lastAttempt` 核对停止阶段、结果码、固定拒绝原因和是否已开始本地输入；这里只返回固定状态，不返回凭据或屏幕内容。记录在应用进程重启、关闭独立解锁授权或解除配对后清空。

### 4. 手机端控制权保护
- **即时暂停控制**：“访问”页提供两级暂停开关，手机常驻通知栏也提供了快捷控制入口，随时可点击“暂停操作”或“暂停全部访问”。暂停生效期间，来自外部 Agent 的对应请求将被立即拒绝。
- **敏感窗口防护**：主 APK 本身启用了系统安全窗口保护（`FLAG_SECURE`），远程工具无法窥探或操作自身设置界面。若屏幕呈现密码输入框、锁屏界面或未授权系统浮层，相关感知与操作请求将自动中止。

---

## 第三步：接入 AI Agent / Harness

Bridge 支持通过两种标准方式接入任意 MCP 客户端。

### 方式一：Streamable HTTP（推荐）
适用于支持 HTTP/SSE 协议的 MCP 客户端（如各类远程或本地智能体框架）：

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

> **说明**：将 `<harnessToken>` 替换为你本地 `bridge.config.json` 中的实际令牌。

### 方式二：本地 stdio 模式
适用于仅支持本地命令行子进程的客户端（例如 Claude Desktop）：

```json
{
  "mcpServers": {
    "phone": {
      "command": "node",
      "args": [
        "/absolute/path/to/android-phone-bridge/dist/cli.js",
        "mcp",
        "--config",
        "/absolute/path/to/bridge.config.json"
      ]
    }
  }
}
```

- 请确保填写的脚本与配置文件路径为绝对路径。
- 在 Windows 环境下路径应形如 `C:/Users/YourName/android-phone-bridge/dist/cli.js`。
- stdio 模式属于轻量本地代理，底层的 Bridge 服务进程本身必须已经处于运行状态。

### 升级与版本核对

更新源码后执行 `npm ci`、`npm run build`，再重启常驻 Bridge 服务；只重启 stdio 子进程不会替换旧的 `serve` 进程。systemd 部署可使用 `sudo systemctl restart phone-bridge`。重启会结束在途请求，操作结果未知时先观察手机，不要自动重放。

通过 `phone_status.bridge` 或 `node dist/cli.js status` 返回的 `bridge` 核对运行版本、协议与 `supportedTools`。手机离线时仍可查看服务端信息；手机在线后再结合 `appVersion` 和逐工具授权 `tools` 确认设备支持。升级后的 `phone_key`、`phone_lock`、`phone_gesture` 和 `phone_media_read` 开关默认关闭，需要在手机“访问”页单独开启。媒体内容读取还需对应 Android 图片或视频权限，开启媒体列表不会自动开启内容读取；后台剪贴板读取可在“设置”启用并授权非 Root Shizuku，未获准读取时返回明确错误。

使用复合手势、批量执行、查询筛选或精确控件定位时，一并升级手机 APK、常驻 Bridge 和本地 stdio 适配器。旧的单次请求可以继续使用，无需修改配对数据。先用空参数调用 `phone_status`，确认 `bridge.supportedTools` 含 `phone_batch`，并且手机返回 `batch.maxSteps`。批量调用沿用各步权限，旧手机不会自动拆分或重放请求。

`TOOL_NOT_SUPPORTED_BY_BRIDGE` 表示当前常驻服务尚未注册工具，通常需要重新构建并重启；`BRIDGE_AUTH_FAILED` 与 `BRIDGE_ACCESS_DENIED` 分别表示凭证及访问检查被拒绝，和网络不可达分开报告。

---

## 生产环境与网络配置

若手机与 Bridge 不在同一局域网，或需长期稳定运行服务，建议使用反向代理终结 TLS。

### 1. Ubuntu 环境：Caddy 反向代理（推荐）
在具备公网 IP 或配置了动态域名的主机上，使用 Caddy 提供 HTTPS 访问。Bridge 依然监听本地回环地址（`127.0.0.1:8787`）。

**`bridge.config.json` 示例**：
```json
{
  "host": "127.0.0.1",
  "port": 8787,
  "publicUrl": "https://phone-bridge.example.com",
  "harnessToken": "<init 自动生成的随机令牌>",
  "stateFile": "bridge-state.json",
  "requestTimeoutMs": 30000,
  "allowInsecureLan": false
}
```

**最小 `Caddyfile`**：
```caddyfile
phone-bridge.example.com {
    reverse_proxy 127.0.0.1:8787
}
```
Caddy 会自动申请并续期证书，且天然支持 WebSocket 协议升级。

### 2. 使用 systemd 实现服务守护（Ubuntu）
创建服务文件 `/etc/systemd/system/phone-bridge.service`：

```ini
[Unit]
Description=Android Phone Bridge Service
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=YOUR_USER
WorkingDirectory=/home/YOUR_USER/android-phone-bridge
ExecStart=/usr/bin/node /home/YOUR_USER/android-phone-bridge/dist/cli.js serve --config /home/YOUR_USER/android-phone-bridge/bridge.config.json
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
```

替换其中的用户名和 Node 实际绝对路径（可通过 `command -v node` 查询），保存后执行：
```sh
sudo systemctl daemon-reload
sudo systemctl enable --now phone-bridge
```

使用独立程序时，把 `ExecStart` 改为 `/你的安装目录/phone-bridge serve --config /你的数据目录/bridge.config.json`，其余守护配置相同。

### 3. Windows 11 环境部署
在 Windows 系统中，可直接在 PowerShell 中运行。若需开机后台自启：
1. 可在 Windows 任务计划程序中添加任务，在用户登录后以后台方式执行 `phone-bridge.exe serve --config bridge.config.json`（源码方式使用 `node.exe dist/cli.js serve --config bridge.config.json`）；
2. 配置任务失败后自动重启，工作目录设定为项目根目录；
3. 配合同机运行的 Caddy 提供 HTTPS 反代，或配合局域网穿透工具。注意 Windows 防火墙仅开放必要端口。

### 4. Bridge 原生 TLS 方案
若不希望部署外部反向代理，Bridge 也支持直接挂载证书文件：

```json
{
  "host": "0.0.0.0",
  "port": 8787,
  "publicUrl": "https://phone-bridge.example.com:8787",
  "tls": {
    "certFile": "certs/fullchain.pem",
    "keyFile": "certs/privkey.pem"
  }
}
```
证书必须匹配访问域名，且必须受 Android 系统的根证书信任库认可。切勿将证书私钥提交至公共代码仓库。

---

## 本地局域网测试模式（允许明文 HTTP）

在受信任的家庭或实验室局域网中进行本地调试时，可免去证书配置：
1. 将 `bridge.config.json` 中的 `host` 设置为 `0.0.0.0`，`publicUrl` 设置为电脑局域网 IP（例如 `http://192.168.1.100:8787`）；
2. 在配置中显式声明 `"allowInsecureLan": true`；
3. 手机端在输入配对地址时，**必须勾选“仅本地开发：允许 HTTP 明文”**选项。

> **安全警示**：明文传输不具备加密保护，切勿在公网或不受信的网络环境中使用此模式。

---

## 运维管理与凭证撤销

- **凭据文件安全**：`bridge.config.json` 包含 Harness 管理令牌，`bridge-state.json` 包含已绑定设备的散列凭据，系统默认以严格权限保存，切勿外泄。
- **正常解绑**：在手机端界面点击“解除配对”即可，手机将切断连接并通知 Bridge 注销设备身份。
- **紧急撤销**：若手机设备离线或丢失，可直接在 Bridge 端执行撤销命令，彻底使当前设备凭证作废：
  ```sh
  node dist/cli.js revoke --config bridge.config.json
  ```
  执行后旧设备将无法再次接入，后续连接需重新生成配对码。
