**中文** | [English](DEPLOYMENT-EN.md)

# 部署与使用指南

本文介绍如何启动 Bridge 服务、安装并配对手机端 APK，以及将设备接入 AI Agent（如 Claude Desktop 或自建 Harness）。

---

## 整体拓扑

```text
[ AI Agent / Harness ]
         │ (MCP 协议：Streamable HTTP 或 stdio)
         ▼
[ Bridge 桥接服务 ] (运行在电脑或服务器上，容器或独立程序)
         ▲
         │ (安全 WebSocket：HTTPS/WSS，手机主动出站)
[ Android 手机 (APK) ] (Android 11+，无障碍服务 + 前台服务保活)
```

- **Bridge**：负责签发一次性配对码、存储设备身份散列，并将手机能力封装为标准 MCP 接口。
- **Android APK**：主动向 Bridge 建立 WebSocket 长连接，按授权执行来自 Agent 的调用，并支持在本地随时暂停。

---

## 第一步：运行 Bridge 桥接服务

可选择 Docker Compose、单文件可执行程序或从源码运行。三种方式共享相同的 `pair`、`status`、`revoke` 与 `mcp` 子命令，配置和设备身份保存在程序外部以便升级保留。

### 方式一：Docker Compose

安装 Docker Engine 和 Compose 插件后，克隆仓库并复制配置模板：

```sh
cp .env.example .env
```

将 `.env` 中的 `BRIDGE_PUBLIC_URL` 改为手机可访问的 HTTPS 地址（例如 `https://phone-bridge.example.com`），并按后文配置 TLS 反向代理。接着启动服务：

```sh
docker compose up -d --build
docker compose ps
docker compose exec bridge node /app/dist/cli.js pair
```

镜像内已包含 Node.js 与运行时依赖，宿主机无需单独安装 Node.js。Compose 默认从源码构建；若使用 GHCR 预构建多架构镜像，在 `.env` 中设置 `PHONE_BRIDGE_IMAGE=ghcr.io/hsd221/android-phone-bridge:<版本>`，正式版可用 `:latest` 或具体版本号如 `0.4.0`，预发布版填写对应标签，再执行 `docker compose pull && docker compose up -d --no-build`。离线环境可从 Release 下载 `phone-bridge-container.tar` 并通过 `docker load -i phone-bridge-container.tar` 导入后引用。

容器默认只映射宿主机 `127.0.0.1:8787` 供外部 HTTPS 反向代理转发。容器内部监听 `0.0.0.0:8787`，`behindProxy: true` 明确允许这一内部明文代理，手机端连接仍走 HTTPS/WSS。容器本身不提供证书或反向代理；若反代同在 Docker 中运行，应接入同一网络并转发至 `bridge:8787`，同时保留原始 `Host` 与 WebSocket 升级头。

首次启动会随机生成 `harnessToken`，并在命名卷 `bridge-data` 下以非 Root 权限写入 `/data/bridge.config.json` 与 `/data/bridge-state.json`。重建或升级容器不会覆盖已有配置与身份；`.env` 仅用于首次初始化，后续修改需直接编辑数据卷中的配置并重启。迁移时请备份 `bridge-data` 卷，不要将其提交到 Git 或打包进镜像。`docker compose down` 会保留数据卷，`docker compose down -v` 会删除数据卷。

管理命令同样在容器内执行：

```sh
docker compose exec bridge node /app/dist/cli.js status
docker compose exec bridge node /app/dist/cli.js pair --qr
```

HTTP MCP 接入需从宿主机数据卷读取 `bridge.config.json` 中的 `harnessToken` 作为 `/mcp` 的 Bearer 令牌；仅支持 `stdio` 的本地客户端可使用 `docker compose exec -T bridge node /app/dist/cli.js mcp`（`-T` 避免终端控制字符干扰协议流）。

仅用于可信局域网调试时，可在首次启动前设置 `BRIDGE_PUBLIC_URL=http://<局域网IP>:8787`、`BRIDGE_BIND_ADDRESS=<局域网IP>` 与 `BRIDGE_ALLOW_INSECURE_LAN=true`，并在手机端手动开启允许本地 HTTP。不要把容器内部 IP、`0.0.0.0` 或 `127.0.0.1` 填作手机访问地址。

### 方式二：单文件可执行程序

若所选 [Release](https://github.com/hsd221/android-phone-bridge/releases) 包含 `phone-bridge-<版本>-linux-x64`、`linux-arm64` 或 `windows-x64.exe`，下载对应文件并对照 GitHub Releases 页面展示的 SHA-256 摘要校验（Linux 可用 `sha256sum <文件名>`，Windows 可用 `Get-FileHash -Algorithm SHA256 <文件名>`）。程序内嵌 Node.js 运行时，Linux 需 glibc 环境，Windows 推荐 Windows 11。

将可执行文件放入专用目录（Linux 先执行 `chmod +x <文件名>`，可重命名为 `phone-bridge`）：

```sh
./phone-bridge init --config bridge.config.json --public-url https://phone-bridge.example.com
./phone-bridge serve --config bridge.config.json
# 在另一终端生成二维码
./phone-bridge pair --config bridge.config.json
```

Windows PowerShell 使用 `.\phone-bridge.exe`，参数一致。默认监听 `127.0.0.1:8787`，需按后文配置 HTTPS 反向代理。`stateFile` 与 `tls` 相对路径均以配置文件所在目录为基准，升级时仅替换可执行文件即可保留数据；`--version` 查看版本，`PHONE_BRIDGE_CONFIG` 可覆盖默认配置路径。

### 方式三：从源码运行

#### 环境要求
- **Node.js**：22.0.0 及以上
- **系统**：Ubuntu Linux（推荐 24.04+）或 Windows 11

#### 编译与初始化
```sh
npm ci
npm run build
node dist/cli.js init --config bridge.config.json
```

`init` 会自动生成高强度随机 `harnessToken` 并写入 `bridge.config.json`；若该文件已存在则不会覆盖。

#### 启动服务
```sh
node dist/cli.js serve --config bridge.config.json
```

默认监听 `127.0.0.1:8787`，需保持进程持续运行。

### 文件传输与图片大小

先为 `transferDir` 创建专用目录。相对路径以 `bridge.config.json` 所在目录为准。凭据、设备状态、部署文件和可执行文件搜索路径应放在共享目录之外。Docker 部署请使用容器用户可写的持久化目录。Bridge 通过硬链接避免覆盖已有文件，因此接收目录需支持硬链接。

可在现有配置中加入以下可选字段，保存后重启 Bridge。

```json
{
  "transferDir": "shared-files",
  "maxFileBytes": 67108864,
  "defaultImageBytes": 2097152
}
```

- 省略 `transferDir` 时无法列出 Bridge 目录或传输文件。手机端在 **访问 → 文件传输** 中选择可读写的文件夹，再分别开启所需工具。点击 **停止共享此文件夹** 可撤销授权。
- `maxFileBytes` 限制单个文件的传输字节数，默认 64 MiB。单次调用可通过 `maxBytes` 进一步调低。传输沿用 `requestTimeoutMs`，默认 30 秒，最长 60 秒。
- `defaultImageBytes` 设置媒体图片读取和截图的默认字节数，批量调用同样生效。单次调用的 `maxBytes` 优先。未配置时媒体读取默认 1 MiB、截图默认 6 MiB。内联内容允许 1 字节至 8 MiB，更大的原图可通过[文件传输](PROTOCOL.md#文件与图片传输)复制。
- 新工具、缩略图选项和截图字节限制需要同时更新两端。原有配置和配对数据可以继续使用。

### 生成二维码与配对码
在另一终端执行：

```sh
node dist/cli.js pair --config bridge.config.json
```

交互式终端会输出黑白二维码、服务地址与 16 位大写十六进制配对码（64-bit 熵）：

- 配对码**有效期 5 分钟**，**单次有效**；重新运行 `pair` 会立即使旧码失效。
- 输出重定向时默认不画二维码；`--qr` 强制输出、`--no-qr` 仅输出文本、`--json` 输出 JSON。二维码内含临时配对凭据，不要将终端截图或输出写入共享日志。
- 扫码时保证完整二维码与四周白色留白同时可见；终端发生折行时可拉大窗口或调小字号，也可手动输入文字配对码。
- `serve` 进程不打印配对码以免落盘到日志；已有设备绑定时，`pair` 会提示先解除旧设备。

查看当前连接状态：

```sh
node dist/cli.js status --config bridge.config.json
```

---

## 第二步：安装与配置手机端应用

### 1. 获取或编译 APK
从 [GitHub Releases](https://github.com/hsd221/android-phone-bridge/releases) 下载 `phone-bridge-<版本>.apk` 并核对页面展示的 SHA-256 摘要，或自行编译（需 **JDK 17**、**Android SDK Platform 36** 与 **Build Tools 35.0.0**，配置 `ANDROID_HOME`）：

```sh
cd android
./gradlew :app:assembleDebug :demo:assembleDebug
# Windows PowerShell：
# .\gradlew.bat :app:assembleDebug :demo:assembleDebug
```

产物路径：
- 主应用 APK：`android/app/build/outputs/apk/debug/app-debug.apk`
- 独立演示应用 APK：`android/demo/build/outputs/apk/debug/demo-debug.apk`

正式包使用 `./gradlew :app:lintRelease :app:assembleRelease`。通过环境变量传入 `PHONE_BRIDGE_KEYSTORE`（绝对路径）、`PHONE_BRIDGE_STORE_PASSWORD`、`PHONE_BRIDGE_KEY_ALIAS` 与 `PHONE_BRIDGE_KEY_PASSWORD` 时输出签名包 `android/app/build/outputs/apk/release/app-release.apk`，否则生成未签名包。请妥善保管密钥，不要提交到仓库；覆盖升级已安装版本需沿用原签名证书并递增 `versionCode`。Release 构建关闭了调试标志。

### 2. 安装与配对
1. 将 APK 安装至 **Android 11（API 30）及以上**设备（无需 Root）。
2. 打开“连接”页，点击“扫码配对”并授予相机权限后扫描终端二维码；核对服务地址点击“填入配对信息”，再点击“配对并连接”（也可手动填写地址与配对码，拒绝相机权限不影响手动配对）。若使用明文 HTTP，需开启“允许本地 HTTP 连接”。
3. 配对成功后，手机端通过 Android Keystore 加密保存设备令牌，网络可用时自动在后台保持重连。

> **注意**：不要把 `bridge.config.json` 中的 `harnessToken` 填入手机端，手机使用独立的配对码交换流程。

扫码解码在本地完成，相机画面不保存、不上传，也不依赖 Google Play 服务或模型下载；离开扫码页即释放相机。扫码只负责填充地址与配对码，不会更改工具或应用授权。

### 3. 权限与授权配置
新装应用时，所有工具开关与应用访问默认关闭，需在手机端按需开启：

- **系统权限**（在“设置”页核对状态并跳转对应系统页面）：
  - **无障碍服务**：用于读取界面层级、定位控件、点击滑动与截屏。部分定制 ROM 需先在系统“应用详情”里开启“允许受限制的设置”。
  - **位置权限**：需要 `phone_location` 时授予精确位置，并在后台定位中选择“始终允许”。
  - **前台通知与后台保活**：允许通知并关闭激进电池优化 / 开启自启动，避免系统在后台杀掉长连接。
- **按应用授权**：
  - 在“访问 → 应用权限”按名称或包名搜索。若弹出软键盘后报错 `APP_DENIED`，可搜索“输入法”或“最近拦截”按需开启权限；在“设置”启用并授权非 Root Shizuku 后还可补充发现系统隐藏应用，或用“添加包名”手动录入。
  - **白名单**（默认）：支持多选与批量修改。“一键全部开启”会同时开启全部工具和当前目录中所有应用（含筛选外条目）的读写权限；未列出及后续新装应用仍默认禁止。
  - **黑名单**：默认放行外部应用。切换前可先勾选敏感应用，在弹窗中一并禁止已选应用，之后可单独开关读取或操作；两项都放行即移出黑名单。
  - **YOLO**：允许读取和操作所有外部应用（包括黑名单内条目）。切回白名单或黑名单即可恢复各自设置。
  - **风险提示**：黑名单与 YOLO 会覆盖隐藏及新装应用，可能暴露聊天、金融和通知内容。切换模式不改变工具开关、系统权限、独立解锁授权或暂停状态；桥自身界面与无法核实归属的窗口始终拦截。

#### 可选：手机本地解锁
1. 进入“访问 → 本地解锁设置”，选择与系统锁屏一致的 PIN、密码或九宫格图案，点击“保存到本机”（点选图案时跨过的中点由系统自动补全）。此设置不会更改 Android 系统锁屏。
2. 开启“允许远程请求解锁”、`phone_unlock` 工具开关与系统无障碍服务。“一键全部开启”和“开启全部工具”都不会自动打开解锁授权；保存或更换凭据保持当前解锁授权不变。
3. Agent 先查 `phone_status.screen`，再以空参数 `{}` 调用 `phone_unlock`。**不要在对话、MCP 参数或 Bridge 配置中填写锁屏凭据**。凭据仅由 Android Keystore 在本机加密保存，不参与网络通信，也不写入日志或系统备份。
4. 无锁屏密码或处于系统信任解锁状态时可不配置本地凭据，直接由系统唤醒并消锁。已配置凭据时，亮屏后会校验系统锁屏容器；若仍处于壁纸界面且无遮挡，会在系统锁屏区域上滑一次等待验证键盘，否则直接校验已有键盘。唤醒窗口的返回键与“取消本次解锁”可随时中止。生物识别验证与未识别的厂商锁屏交给用户处理。
5. 若单次输入未确认成功、被取消或中途断连，手机端会持久锁定后续自动尝试，需手动解锁检查配置后在本地点击“检查后重新允许尝试”（不要让 Agent 自动重试）。设备重启后的首次解锁需人工完成。

开启“Shizuku 增强”后，本地解锁优先使用受限的 shell 服务，输入开始前若不可用则回退无障碍；已开始凭据输入后断开则立即停止，不跨通道重输。唤醒与界面展示仍需系统无障碍服务。

数字 PIN 优先使用 `key_enter` 确认；若不存在该控件，则校验已知 MIUI 自动确认布局（核对完整数字键与空输入状态，无法确认时提示手动解锁）。用 `phone_status` 传入 `{"compact":false}`，即可在 `unlock.lastAttempt` 查看上次尝试的状态（仅返回固定枚举，不暴露凭据或屏幕文本；重启、关闭解锁授权或解绑后清空）。

### 4. 控制权保护
- **两级即时暂停**：在“访问”页或常驻通知栏随时点击“暂停操作”或“暂停全部”，立即拦截对应请求。
- **敏感窗口屏蔽**：主应用界面启用了 `FLAG_SECURE` 且硬编码禁止远程访问自身包名；出现密码输入框、锁屏或未授权浮层时同样自动中止。

---

## 第三步：接入 AI Agent / Harness

### 方式一：Streamable HTTP（推荐）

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

将 `<harnessToken>` 替换为 `bridge.config.json` 中的实际令牌。

### 方式二：本地 stdio 模式
适用于仅支持本地命令行子进程的客户端（如 Claude Desktop）：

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

- 脚本与配置文件均须填写绝对路径，形如 `C:/Users/YourName/android-phone-bridge/dist/cli.js`。使用单文件程序时，直接将 `command` 设为 `/absolute/path/to/phone-bridge`、`args` 设为 `["mcp", "--config", "/absolute/path/to/bridge.config.json"]`。
- `stdio` 只作本地转发代理，底层 `serve` 进程需先保持运行。

### 升级与版本核对

拉取新源码后执行 `npm ci && npm run build`，并重启常驻的 `serve` 进程（仅重启 `stdio` 子进程不会更新旧的 `serve`；systemd 部署可执行 `sudo systemctl restart phone-bridge`）。重启会中断在途请求，状态不明的操作应先观察手机界面再决定后续动作。

调用 `phone_status` 并传入 `{"compact":false}` 查看 `bridge`，或运行 `node dist/cli.js status` 查看运行中的服务端版本、协议号与 `supportedTools`（手机离线时服务端信息仍可用）；手机连线后可进一步结合 `appVersion` 与 `tools` 核对实际权限。新增工具（如 `phone_key`、`phone_lock`、`phone_gesture`、`phone_media_read`）在升级后默认关闭，需在手机“访问”页按需开启。

使用 `phone_gesture`、`phone_batch`、精简查询或 `target` 定位时，需同步升级手机 APK、常驻 Bridge 与本地 `stdio` 适配器。通过完整状态可确认 `bridge.supportedTools` 含 `phone_batch` 且手机返回 `batch.maxSteps`。`TOOL_NOT_SUPPORTED_BY_BRIDGE` 通常表示常驻服务尚未更新重启；`BRIDGE_AUTH_FAILED` 与 `BRIDGE_ACCESS_DENIED` 则对应令牌或 Host/Origin 校验失败。

---

## 生产环境与反向代理

跨局域网使用或长期部署时，建议在 Bridge 前配置 HTTPS/WSS 反向代理。

### 1. Ubuntu：Caddy 反向代理（推荐）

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

Caddy 会自动签发并续期证书，并支持 WebSocket 协议升级。

### 2. Ubuntu systemd 服务守护
创建 `/etc/systemd/system/phone-bridge.service`：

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

将用户名和 Node 路径（`command -v node`）替换为实际值后启动：
```sh
sudo systemctl daemon-reload
sudo systemctl enable --now phone-bridge
```

单文件程序部署将 `ExecStart` 替换为 `/安装目录/phone-bridge serve --config /数据目录/bridge.config.json`。

### 3. Windows 11 部署
1. 在任务计划程序中添加登录触发任务，后台运行 `phone-bridge.exe serve --config bridge.config.json`（源码方式使用 `node.exe dist/cli.js serve --config bridge.config.json`），设置工作目录与失败重启。
2. 搭配本机 Caddy 提供 HTTPS 反代，并仅放行所需防火墙端口。

### 4. Bridge 原生 TLS
也可直接在 `bridge.config.json` 中配置证书路径：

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
证书需匹配 `publicUrl` 域名且受 Android 系统根证书信任；不要将私钥提交到代码仓库。

---

## 本地局域网测试模式（明文 HTTP）

仅在可信局域网调试时可免证书运行：
1. 将 `bridge.config.json` 的 `host` 设为 `0.0.0.0`、`publicUrl` 设为电脑局域网地址（如 `http://192.168.1.100:8787`）；
2. 添加 `"allowInsecureLan": true`；
3. 在手机端“连接”页开启 **“允许本地 HTTP 连接”**。

> 明文通信不具备传输加密保护，不要在公网或不可信网络中使用。

---

## Tailscale 模式（`trustTailnet`）

当 Bridge 与调用方（harness）只通过 [Tailscale](https://tailscale.com)
组网相遇时——例如 Bridge 运行在手机本机的 Termux 中，或运行在一台仅加入
tailnet 的主机上——调用方可能无法出示 `harnessToken`（部分凭据存储只向
HTTPS 源释放密钥，而 Android 版 Tailscale 无法为手机的 MagicDNS 名称签发
受公共信任的证书）。设置 `"trustTailnet": true` 并配置显式对端白名单后，
白名单内经 WireGuard 认证的对端可替代 Bearer 令牌，**但仅限工具调用**
（`/api/call` 与 `/mcp`）。信任边界是白名单本身，而非 tailnet 网段成员
身份：`100.64.0.0/10` 同时覆盖运营商 CGNAT 与其他 VPN；本机应用拨打
Bridge 主机自身的 tailnet 地址时会经回环路由，源地址就是该地址，
Tailscale ACL 看不到这类流量。

**白名单只填写远端调用方的 IP，切勿填写 Bridge 本机的任何地址。**
每项必须是单个 tailnet IP，不能填写 CIDR 网段、带前导零的 IPv4 或带
`%接口名` 的 IPv6。IPv6 的压缩和展开写法等效。Bridge 会排除系统列出的
本机地址，以及 `host` 和 `publicUrl` 中直接写明的 IP。非 root Android
上的 Termux 可能看不到 Tailscale 的 VPN 接口，Bridge 也不会通过解析域名
来补全本机地址。如果系统拒绝列出网卡，白名单内的对端也需要令牌。
无法确认对端地址时，请保持 `trustTailnet` 关闭并使用令牌。

1. 在 `bridge.config.json` 中将 `host` 设为 `0.0.0.0`、`publicUrl` 设为
   Bridge 的 tailnet 地址（如 `http://100.x.y.z:8787`），并设置
   `"allowInsecureLan": true`、`"trustTailnet": true` 与
   `"trustTailnetPeers": ["100.a.b.c"]`（调用方节点的确切 tailnet 地址）
   ——或在 `init` 时传入 `--allow-insecure-lan --trust-tailnet
   --trust-tailnet-peer 100.a.b.c`（对端参数可重复；`http://100.x.y.z:8787`
   的 publicUrl 同样需要 `--allow-insecure-lan`）。启用 `trustTailnet`
   而白名单为空是配置错误。配对前在手机端开启**“允许本地 HTTP 连接”**。
2. 用 Tailscale ACL 限制该端口，仅允许调用方节点访问，例如只放行调用方
   节点到 Bridge 节点的 `tcp:8787`。这是纵深防御：白名单已决定谁能调用
   工具，但其他 tailnet 设备仍可访问 `/health`，也能消耗 `/pair` 共享的
   每分钟 30 次配对尝试额度。ACL 可以限制这些访问。注意
   子网路由器——经其 SNAT 转发的流量会以路由器的 tailnet 地址到达，
   只有确需信任其后全部设备时才把路由器加入白名单。
3. 手机端按应用/按工具授权与暂停控制仍是第二层防线，不受此选项影响。

仍然生效的边界：

- 来源既非回环、也非 tailnet（`100.64.0.0/10`、
  `fd7a:115c:a1e0::/48`）的请求在 HTTP 与 WebSocket 上均被拒绝（`403`），
  因此绑定 `0.0.0.0` 不会把 Bridge 暴露给 Wi-Fi 局域网。
- 回环地址和 Bridge 已识别的本机地址即使出现在白名单中，调用工具也仍需令牌。
- 不在白名单内的 tailnet 网段来源同样不获得信任，调用工具仍需令牌。
- `/admin/*`（配对、撤销、状态）始终要求 `harnessToken`，即使来自
  tailnet。
- 手机配对与设备 WebSocket 仍分别要求配对码与设备令牌。
- `trustTailnet` 不能与 `behindProxy` 同时使用：代理之后看到的源地址
  是代理的，而不是调用方的。

tailnet 链路的传输加密由 WireGuard 提供；Bridge 在手机本机时，
手机↔Bridge 为回环链路，Bridge 在其他 tailnet 主机时则同样走 WireGuard。
在共享 tailnet 上启用此模式前，务必先完成第 2 步的 ACL 限制，并将白名单
限定为确切的调用方节点——每个白名单对端都能在手机端应用/工具授权范围内
调用工具。

---

## 运维与凭证撤销

- **文件权限**：`bridge.config.json` 含 `harnessToken`，`bridge-state.json` 含设备散列凭据，建议维持 `0600` 权限，不要外泄或提交到仓库。
- **正常解绑**：在手机端点击“解除配对”，断开连接并同步注销 Bridge 上的设备身份。
- **离线撤销**：手机离线或丢失时，直接在 Bridge 主机执行：
  ```sh
  node dist/cli.js revoke --config bridge.config.json
  ```
  旧设备凭证随即作废，重新连接需再次生成配对码。
