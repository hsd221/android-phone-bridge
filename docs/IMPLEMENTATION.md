**中文** | [English](IMPLEMENTATION-EN.md)

# 技术实现与架构设计

说明 Android Phone Bridge 的模块划分与核心实现细节；测试矩阵与机型兼容记录见 [测试与设备验收记录 (TESTING.md)](TESTING.md)。

---

## 模块职责划分

代码库由三个核心部分组成：

| 模块 | 核心职责 | 依赖与技术栈 |
| :--- | :--- | :--- |
| `bridge` | 配对码生成与校验、设备身份散列存储、管理手机 WebSocket 长连接、请求生命周期与超时调度，并暴露标准 MCP 接口与命令行工具。 | Node.js 22+、MCP SDK、TypeScript、ws |
| `android` | 手机端原生应用。通过前台服务保活、主动发起长连接、利用无障碍服务解析界面层级与模拟手势、获取定位，并提供本地权限管理与扫码界面。 | Android 11+ (API 30+)、Kotlin、OkHttp、Coroutines、ZXing Core |
| `protocol` | Bridge 与手机间的 WebSocket 通信契约、错误码定义与工具参数规范。 | JSON over WebSocket Schema |

---

## 关键技术细节

三种部署形态共用同一份 Bridge 代码：Docker 多阶段构建剔除开发依赖，以非 Root 用户运行并将配置与身份写入外部数据卷；单文件程序使用 Node.js 22 SEA，将 CLI 与依赖打包为 CommonJS 后注入对应平台的 Node 运行时。`ws` 可选原生加速模块统一走 JavaScript 回退，不从磁盘动态加载插件。`scripts/package-binary.mjs` 要求本机运行 Node.js 22，构建当前平台的可执行文件；分发工作流（手动触发或推送 `v*` 标签）覆盖 Linux x64/arm64 与 Windows x64，并将三平台二进制、OCI 镜像包及校验和上传至 Actions，同时推送多架构镜像至 `ghcr.io/hsd221/android-phone-bridge`（不会自动创建 Release）。

`QrScannerActivity` 通过 Camera2 获取预览与 YUV 图像流，仅将亮度平面传入 ZXing `QRCodeReader` 解码并限制频次，退出或退至后台即关闭相机，不引入额外相机框架或模型文件。二维码经 `PairingPayload` 校验后，在 `MainActivity` 弹出地址确认框并复用常规配对流程。

### 1. 手机主动出站的中继架构
移动设备经常在 Wi-Fi 与蜂窝网络间切换，且大多位于运营商 NAT 或防火墙之后，难以直接作为服务端开放入站端口。系统因此采用反向中继模型：
- Bridge 部署在地址可达的电脑或服务器上；
- 手机端启动后主动向 Bridge 的 `/device` 端点发起 WebSocket 长连接（生产环境走 HTTPS/WSS）；
- 网络切换或断连后由手机端按退避策略自动重连，无需为手机做内网穿透。

### 2. 身份认证与凭据隔离
Agent 与手机使用各自独立的凭据体系：
- **Agent → Bridge**：使用静态的 Harness Bearer 令牌（由 `init` 随机生成并保存在配置文件中）。
- **手机 → Bridge**：使用首次配对时用 5 分钟一次性配对码换取的长期设备令牌。

持久化方式：
- **手机端**：通过 Android Keystore（AES-GCM）加密保存在私有目录，且禁用系统云备份（`allowBackup="false"`）。
- **Bridge 端**：`bridge-state.json` 仅保存设备令牌的 SHA-256 散列值，不落盘明文令牌；即使状态文件泄露，也无法反推出原始凭据。
- **单设备绑定**：一台 Bridge 同时只绑定一部手机，避免多端并发控制冲突。

### 3. 原生无障碍截图与多窗口校验
- **避免 `MediaProjection` 录屏开销**：持续录屏推流耗电发热明显，且系统会反复弹出投屏确认框。Android 11（API 30）起无障碍服务原生支持 `takeScreenshot`，按需单帧截屏即可满足感知需求。
- **多窗口检查与敏感界面拦截**：读取 UI 树或截图时，无障碍服务会核查屏幕上全部可见窗口。只要存在未授权应用、锁屏页面或系统安全窗口（如密码键盘），请求就会被直接拦截。

### 4. 权限控制与请求调度
- **应用授权模式**：在手机端生效。白名单沿用 `apps` 字段；黑名单仅将受限应用保存在 `appRestrictions` 中（`appMode` 缺失或不可识别时按白名单处理），切换黑名单与禁止所选应用在同一次提交中完成；YOLO 模式不改动两份名单。窗口检查、控件读取、通知读取及启动应用共用同一套权限判断。
- **默认拒绝策略**：所有工具开关（定位、读屏、截屏、打开应用、点击、滑动、手势、输入、按键、锁屏、解锁等）与应用读写权限默认关闭，读取与操作分开授权。`phone_key` 与 `phone_lock` 不继承旧版能力组授权，需单独开启；派发动作前核查真实前台与全部可见窗口的操作权限。
- **主动锁屏（`phone_lock`）**：调用无障碍 `GLOBAL_ACTION_LOCK_SCREEN`，不模拟电源键也不走 Shizuku。派发前核对动作可用性与请求期限；若设备已锁屏则直接返回而不唤醒屏幕。接口返回值仅表示系统已受理请求，实际锁屏状态由 `phone_status.screen` 确认。
- **剪贴板读取（`phone_clipboard`）**：Android 在后台读取剪贴板时返回 `null`，无法区分“内容为空”和“系统拒绝”，因此统一报 `CLIPBOARD_UNAVAILABLE`。开启非 Root Shizuku 增强后，专用 shell UID 2000 `UserService` 会先校验调用方 Binder UID，再通过固定剪贴板方法读取本用户剪贴板（未知系统签名保守失败），仅取首项已有文本与截断标记，不解引用 URI 或 Intent；锁屏时拒绝读取，返回前再次核验授权与请求有效性。
- **有界媒体读取（`phone_media_read`）**：独立默认拒绝，不继承 `phone_media` 或能力组开关，也不走 Shizuku。仅接受规范的 external 图片/视频条目 URI，并要求对应的 Android 媒体权限。IO 线程先核验 MIME 类型与声明大小，再流式读取最多 `maxBytes + 1` 字节（默认 1 MiB、硬上限 4 MiB），分块读取及返回前持续检查取消与授权，超限直接报错而不返回截断数据。Bridge 将常见图片转为 MCP 图像块，其余媒体转为嵌入资源，文本元数据中不再重复 Base64。
- **串行调度与 `phone_batch`**：手机端最多接受 8 个在途请求，每个请求带唯一 UUID 与绝对截止时间（默认 30 秒）。`phone_batch` 占一个槽位并整批持有执行锁：`sequence` 模式在步骤间让出主线程、遇错即停；`parallel` 模式仅允许互不重复的读工具共享取消信号并发读取，并按输入顺序整理结果。权限变更或重连会作废排队中的请求。
- **复合手势（`phone_gesture`）**：通过无障碍连续笔画实现，`holdMs` 原地按住后沿轨迹移动（双指轨迹同步起止）。开始及续接前均检查前台、窗口与点位边界；中途被打断或检查失败时仅尝试原地抬起仍按下的指针。
- **精确控件定位（`UiQuery`）**：在已授权的读屏遍历中筛选节点。`target` 仅接受唯一、已启用、非密码且支持所需动作的控件，派发点击或输入前再次核对窗口、标签、可见性与操作权限，不回退到坐标或焦点；`waitMs` 等待仅以只读方式轮询当前屏幕。
- **不确定结果标记（`outcomeUnknown`）**：若操作已交付 Android 系统执行，但因网络断开或超时未能收到确认回调，Bridge 返回 `outcomeUnknown: true`，提示调用方先观察手机状态，避免盲目重试。

### 5. 基础能力与 Shizuku 增强
- **权限目录**：合并系统可启动应用、输入法、已配置包名与内存中记录的最近被拒包名（最多 12 个，配对身份变化时清空）。开启增强后，只读 `UserService` 在校验 shell UID 2000 与调用 UID 后以当前用户上下文查询更多包名；绑定或查询失败时保留本地目录，不影响权限判断。
- **未 Root 设备基线**：基础感知与操作依赖无障碍和系统权限；增强通道仅接受非 Root Shizuku（shell UID 2000）。
- **受限 `UserService` 增强**：用于应用启动、本地解锁、坐标手势、文本输入、白名单按键与未锁屏后台剪贴板读取。通道选择在动作开始前完成，不可用时回退无障碍；已开始或结果不明的动作不会换路重放。
- **固定输入通道**：ADB 等效路径通过固定 Binder 方法调用系统 `input`，不经过命令解释器；按键仅限 `HOME`、`BACK`、`ENTER`、`TAB`，不开放通用 Shell。

### 6. 手机本地解锁
开启 Shizuku 增强且 shell UID 2000 已授权时，`ShizukuUnlockService` 优先通过 `UiAutomation` 执行本地解锁：PIN 按核验后的数字键坐标点击，密码调用密码框输入与确认动作，图案在核验后的九宫格边界内注入连续触摸轨迹。服务限制调用方为本应用 UID、拒绝 Root、不拉起 `adb` 命令行，结束后即退出并释放自动化连接。

Shizuku 与无障碍路径共用 `KeyguardUi` 的系统窗口归属、默认显示器、遮挡覆盖层及空输入校验；解锁期间会临时包含可见但非重要节点以便核查厂商控件，结束后恢复原无障碍标志。若在连接或预检阶段不可用，会先关闭 shell 会话再交由无障碍重新预检（安全拒绝与取消不会降级）；一旦开始凭据输入即先写入持久尝试标记，期间断线或失败直接停止并阻止后续自动尝试。成功响应通过 `path` 区分 `"shizuku"`、`"local_credential"`、`"system"` 与 `"already_unlocked"`。

`phone_unlock` 仅接受空对象 `{}`，同时校验 `phone_unlock` 工具开关、独立解锁授权及未暂停状态。`UnlockActivity` 为不导出的短时安全唤醒窗口，凭据不经过 `Intent` 传递：未配置本地凭据时请求系统消锁；已配置凭据时仅负责亮屏并进入系统界面校验，若仍停留在锁屏壁纸且未弹出键盘，则在确认无覆盖遮挡的系统锁屏窗口内上滑一次后等待验证控件（已有键盘则直接校验）。按下返回键或“取消本次解锁”可随时中止。

凭据输入仅识别已知系统锁屏容器：数字 PIN 优先查找 `key_enter`，缺失时才尝试已知 MIUI 自动确认布局（要求受保护的 `pinEntry`、十个完整匹配的数字键 `key0`–`key9`，以及通过 `back_button` / `cancel_button` 与 `delete_button` 确认空态并在逐键输入中核对状态变化；无法确认或中途清空则立即停止）。`LocalUnlockStore` 使用独立 Keystore AES-GCM 密钥加密存储，解除配对时清空凭据并关闭解锁授权。`phone_status.unlock.lastAttempt` 仅在内存中保留 `stage`、`outcome`、`systemDismiss`、`revealAttempted`、`credentialAttempted` 与预设 `reason` 枚举，关闭解锁授权或解绑时清零，不包含节点内容或凭据信息。

---

## 隐私与数据安全

- **Bridge 不落盘内容**：Bridge 只做协议转换与请求转发，手机传回的屏幕树、截图、GPS 坐标与输入文本不会写入日志或本地文件。
- **防自身界面被控（`FLAG_SECURE`）**：主应用界面强制启用系统 `FLAG_SECURE`，策略层硬编码禁止远程查看或操作自身包名，防止 Agent 读取或修改自身授权配置。
