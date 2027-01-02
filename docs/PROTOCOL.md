**中文** | [English](PROTOCOL-EN.md)

# 手机桥接协议规范 (Protocol v1)

定义 Bridge 服务与 Android 客户端之间的通信协议，包括配对握手、WebSocket 会话、消息契约及 MCP 工具映射。

---

## 一、连接基线

1. **传输安全**：
   - 生产环境使用 HTTPS 与 WSS。
   - 手机端强制走系统默认证书链校验，拒绝任意自签名证书。
   - 仅在开发调试模式下，且 Bridge（`allowInsecureLan: true`）与手机端均显式开启明文开关时，才允许使用 HTTP/WS。
2. **连接方向**：
   - 手机始终作为客户端，主动向 Bridge 的 `/device` 路径发起出站 WebSocket 长连接。

---

## 二、身份认证与设备配对

配对采用“一次性配对码 → 长期设备令牌 → 服务端散列存储”流程。单台 Bridge 仅支持一对一绑定，更换设备前需先解除旧绑定。

### 1. 生成配对码（Bridge 端）
- **接口**：`POST /admin/pair`
- **鉴权**：Header 携带 `Authorization: Bearer <harnessToken>`
- **规则**：
  - 生成 16 位大写十六进制配对码（64-bit 熵），有效期 5 分钟。
  - 重新生成配对码会使上一枚未使用配对码立即失效。

### 2. 扫码载荷格式
CLI 二维码使用 UTF-8 JSON（版本独立于 WebSocket `protocol`）：

```json
{
  "type": "phone-bridge-pair",
  "version": 1,
  "url": "https://phone-bridge.example.com",
  "code": "0123456789ABCDEF",
  "expiresAt": 1794430000000
}
```

`expiresAt` 为毫秒级 Unix 时间戳（上方仅作结构示例）。载荷上限 4096 字符，不接受未知字段。`url` 必须是不含凭据、路径、查询参数或 fragment 的 HTTP(S) origin；`code` 为 16 位大写十六进制字符串。

手机端扫码后先校验类型、版本、地址、过期时间与格式，再交由用户确认并填入表单。扫码不发起网络请求、不携带 `harnessToken` 或设备令牌，也不会修改 HTTP、工具或应用授权；最终 `/pair` 交换需用户点击触发，有效期和单次性以服务端为准。

### 3. 交换设备身份（手机端）
- **接口**：`POST /pair`
- **限流**：单实例每分钟全局最多 30 次尝试。
- **请求 JSON**：
  ```json
  {
    "code": "ONE_TIME_CODE",
    "deviceId": "00000000-0000-0000-0000-000000000000",
    "label": "My Pixel Phone"
  }
  ```
- **成功响应**：
  ```json
  {
    "protocol": 1,
    "deviceId": "00000000-0000-0000-0000-000000000000",
    "token": "256-bit-random-secret-token"
  }
  ```
- **持久化策略**：
  - **Bridge 端**：仅在 `bridge-state.json` 保存 `token` 的 SHA-256 散列值，明文令牌不落盘。
  - **手机端**：通过 Android Keystore（AES-GCM）加密保存长期令牌，并禁用系统云备份（`allowBackup="false"`）。

---

## 三、WebSocket 会话管理

配对成功后，手机端向 `/device` 建立长连接。

### 1. 握手流程
手机端在 HTTP 升级请求头中携带设备令牌（不要放在 URL 查询参数中）：
```http
Authorization: Bearer <phone-token>
```

连接建立后：
1. **手机端发送 `hello`**（连接后 10 秒内发送，超时由 Bridge 断开）：
   ```json
   {
     "type": "hello",
     "protocol": 1,
     "deviceId": "00000000-0000-0000-0000-000000000000"
   }
   ```
2. **Bridge 校验并回复 `ready`**：
   ```json
   {
     "type": "ready",
     "protocol": 1,
     "deviceId": "00000000-0000-0000-0000-000000000000"
   }
   ```
   收到 `ready` 后，手机端界面显示为“已连接”。

### 2. 心跳与重连
- 双方定期收发 WebSocket Ping/Pong，超时未响应则断开清理连接。
- 同一设备重新连入时，Bridge 主动断开旧连接并将旧连接上的在途请求置为失败。

### 3. 解除配对与凭证撤销
- **在线撤销**：
  - 手机端：`DELETE /device/revoke`（携带手机 Bearer 令牌）。
  - 管理端：`POST /admin/revoke`（携带 `harnessToken`）。
  - Bridge 收到后立即删除散列记录并关闭长连接。
- **离线解绑**：
  - 手机在无网时解除配对会立即销毁本地加密身份并拒绝后续调用，同时加密暂存待撤销凭据，网络恢复后自动请求 Bridge 注销。
  - 管理员也可随时通过 `node dist/cli.js revoke` 从 Bridge 单方面撤销旧设备。

---

## 四、请求调度与执行规范

### 1. 请求数据结构
```json
{
  "type": "request",
  "protocol": 1,
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "issuedAt": 1793140000000,
  "expiresAt": 1793140030000,
  "tool": "phone_tap",
  "args": {
    "packageName": "com.example.app",
    "x": 360,
    "y": 720
  }
}
```

- **时间戳与超时**：毫秒级 Unix 时间戳，默认超时 30 秒（上限 60 秒）。
- 对支持结构化原因的调用方，Bridge 在请求外层附带 `acceptErrorReason: true`。手机仅在收到此标志时返回可选的 `error.reason`，以兼容严格校验错误字段的旧版 Bridge。MCP 的 HTTP 和 stdio 入口自动启用，直连 `/api/call` 可通过请求头 `X-Phone-Bridge-Error-Reason: 1` 启用。旧版手机仍可只返回错误码和消息。
- **调度语义**：
  - **串行队列**：手机端最多接收 8 个在途请求。批次占一个槽位，执行期间不穿插其他请求；写操作始终串行，仅同一批次内声明为并行的不同读工具可并发执行。
  - **去重与校验**：手机端记录近期请求 ID 防止重放；真正执行前再次检查权限、暂停标志与 `expiresAt`。
  - **UI 快照生命周期**：`phone_ui` 返回的 `nodeId` 仅对本次快照有效，界面变化、交互操作或重连后即失效。

### 2. 工具列表与坐标体系

协议共包含 23 项工具（完整 Zod Schema 见 `bridge/src/protocol.ts`）：

- `phone_status`：查询连接状态、Android 版本、两级暂停标志、逐工具权限（`tools`，保留旧版 `capabilities` 兼容字段）、应用授权及 Shizuku 状态。`appVersion` 与 `appVersionCode` 标识手机端版本；`screen` 返回亮屏、锁屏、设备锁与首解状态；`unlock` 返回独立授权、本地凭据是否已配置、重试阻塞标志及 `lastAttempt` 固定字段（不包含凭据或屏幕内容）。
- `phone_device_info`：返回机型、Android 版本、安全补丁、电量与充电状态、屏幕分辨率、密度、语言与时区。
- `phone_apps`：列出可启动应用及版本（`includeSystem: true` 包含系统应用）。支持 `query`（按名称或包名不区分大小写子串搜索）、`offset`（0–100000）、`limit`（1–200，分页/搜索/精简时默认 50）与 `compact`；返回 `count`、`total` 与 `nextOffset`。不暴露权限页本地补充的隐藏包。
- `phone_notifications`：读取活动通知标题和正文摘要（需开启系统通知访问并授权目标应用读取）。
- `phone_clipboard`：空参数 `{}`，要求设备未锁屏并开启该工具。启用并授权非 Root Shizuku 时优先通过 shell UID 2000 服务读取本用户剪贴板，否则回退原生 API。成功时返回 `available: true`、`hasText`、`text`（首项文本，最多 10000 个 UTF-16 代码单元）、`label`（最多 200 字符）、`truncated`、`path`（`android` 或 `shizuku`）及 `capturedAt`；非文本项返回 `hasText: false, text: null`（不读取 URI/Intent）。两条路径均返回空值时统一报 `CLIPBOARD_UNAVAILABLE`（Android 无法区分空剪贴板与后台拒读）。
- `phone_set_clipboard`：替换文本剪贴板，受工具及操作授权控制（系统可能弹出剪贴板隐私提示）。
- `phone_media`：按 `images`、`videos` 或 `all` 列出共享媒体元数据（`all` 合并后按添加时间倒序取前 `limit` 项），需授予对应 Android 媒体权限，不返回文件内容。
- `phone_media_read`：参数 `{uri, maxBytes?, onOversize?, thumbnailMaxDimension?}`。仅接受 `phone_media` 返回的规范条目 URI（`content://media/external/images/media/<id>` 或 `content://media/external/video/media/<id>`，`id` 为无前导零正 64 位有符号整数），拒绝自定义 provider、查询参数、fragment 或转义路径。需单独开启工具并保有对应图片/视频系统权限。`maxBytes` 为 `1`–`8388608`（默认 `1048576`），默认超限报错且不返回截断数据。MIME 需匹配 `image/*` 或 `video/*`。返回 `{uri, mimeType, name, sizeBytes, base64, capturedAt}`；MCP 将常见图片（PNG/JPEG/WebP/GIF）映射为图像块，其余转为嵌入二进制资源，并在文本元数据中省略 Base64。该请求按读取类处理（`pausedOperations` 不阻止，`pausedAll`、撤权或取消会中断）。
- `phone_file_list` 列出手机或 Bridge 共享目录。指定 `side`（`phone` 或 `bridge`），可选目录 `path`（省略表示根目录）、`limit`（1–100，默认 50）和 `offset`（0–100000，默认 0）。`entries` 包含 `name`、`type`（`file` 或 `directory`）和可为空的 `sizeBytes`。使用 `nextOffset` 翻页，为 null 时已到末页。
- `phone_file_transfer` 根据 `direction`（`phone_to_bridge` 或 `bridge_to_phone`）、`phonePath` 和 `bridgePath` 复制单个文件。可传 `maxBytes` 进一步降低 `maxFileBytes` 配置的单文件上限（默认 64 MiB）。返回两端路径、方向、实际 `sizeBytes`、小写十六进制 `sha256` 和 `thumbnail`。
- `phone_unlock`：空参数 `{}`，唤醒并按本机配置尝试解锁。需同时开启 `phone_unlock` 工具、独立解锁授权且未处于暂停；开启全部工具不会开启该授权。PIN、密码和图案不出现在协议字段中。成功返回 `unlocked: true`、`path`（`already_unlocked`、`system`、`local_credential`、`shizuku`）与屏幕状态；Shizuku 在凭据输入开始前不可用可回退无障碍，输入开始后失败不切换路径，也不自动重试。
- `phone_lock`：空参数 `{}`，通过无障碍 `GLOBAL_ACTION_LOCK_SCREEN` 请求锁屏。默认关闭且不继承旧操作能力组授权，受两级暂停控制；未锁屏时需实际前台及全部可见窗口具备操作授权。系统不支持返回 `ACTION_UNAVAILABLE`，拒绝派发返回 `ACTION_REJECTED`，无障碍服务不可用返回 `ACCESSIBILITY_UNAVAILABLE`。成功返回 `accepted: true, alreadyLocked, path`（`accessibility` 或已锁屏时 `none` 而不唤醒屏幕）；结果是否生效以 `phone_status.screen` 为准，结果不明时禁止重放。
- `phone_location`：获取经纬度、精度与时间戳。
- `phone_ui`：读取当前可见窗口的无障碍节点树。保留不可见父容器中的可见子控件，输出 `clickable` 与 `longClickable`，过滤隐藏节点，受节点上限与可见窗口/控件应用授权限制。
- `phone_screenshot`：截取当前屏幕 PNG，可选择超限时返回 JPEG 缩略图。返回 `base64`、图片与屏幕尺寸，`scaleX`、`scaleY` 按实际输出图计算。
  - 默认遇到 `UI_CHANGED` 即丢弃截图并报错。只读预览可传 `retryOnUiChange: true`，在同一窗口发生变化时丢弃第一张，等待 600 毫秒后重新核验授权并最多重拍一次。前台应用、活动窗口 ID、可见窗口集合及所属应用都必须与首次一致。锁屏、撤权、取消、系统拒绝或第二次失败时停止，不会重放批次或操作。
  - MCP 直接返回一个图片块，文本元数据不包含 Base64。图片是否另存为文件由客户端决定。
- `phone_open_app`：启动已授权包名的应用。
- `phone_tap` 接受 `nodeId`、精确 `target` 或物理坐标 `x,y`，三选一。`durationMs` 允许 50–2000 毫秒，默认 50。坐标模式按指定时长按住，是否触发长按取决于系统和应用。节点模式（含 `target`）在 `durationMs >= 500` 时调用 `ACTION_LONG_CLICK`，否则调用 `ACTION_CLICK`。不支持该动作时返回 `ACTION_UNAVAILABLE`。
- `phone_swipe`：按屏幕物理坐标两点滑动。
- `phone_gesture`：必填 `packageName` 与 `path`（2–16 个移动的 `[x,y]` 物理坐标），可选第二指同步轨迹 `secondPath`（起点须与第一指不同）、原地按住 `holdMs`（0–2000，默认 0）与滑动时长 `durationMs`（100–3000，默认 400）。需独立授权与无障碍服务；开始及续接前检查前台、可见窗口与边界，长按后若取消或校验失败仅尝试原地抬起，结果不明时不重试。
- `phone_input`：向 `nodeId`、`target` 或当前焦点输入文本，不自动提交。
- `phone_back`：对预期前台应用触发系统返回。
- `phone_key`：`key` 限 `HOME`、`BACK`、`ENTER`、`TAB`，可选 `packageName` 断言前台应用（省略时按实际前台执行，适合已授权的系统弹窗）。校验全部可见窗口的操作授权且始终拦截锁屏和桥自身界面；Shizuku 可用时走固定按键通道，否则使用无障碍全局动作、IME Enter 或焦点步进。
- `phone_batch`：合并 1–8 步到单个请求中执行（见下文）。

#### 文件与图片传输

先[配置共享目录](DEPLOYMENT.md#文件传输与图片大小)。完整状态中的 `permissions.transferFolder` 表示手机已选择文件夹。两个文件工具都需要手机在线并独立授权，包括查看 Bridge 目录。两者均不参加批量调用。暂停操作会阻止传输，暂停全部还会阻止列目录。

路径以各自共享目录为起点，用 `/` 分隔。复制时两端路径都要包含文件名。目标父目录必须已存在，重名时拒绝写入。拒绝绝对路径、`.`、`..`、空路径段、反斜杠、Windows 保留名称和 Bridge 内的符号链接。

| 用途 | 工具 | 参数 |
| --- | --- | --- |
| 浏览手机图片目录 | `phone_file_list` | `{"side":"phone","path":"Pictures"}` |
| 把 PDF 复制到手机 | `phone_file_transfer` | `{"direction":"bridge_to_phone","bridgePath":"report.pdf","phonePath":"Inbox/report.pdf"}` |
| 把照片传到 Bridge，最多 512 KiB | `phone_file_transfer` | `{"direction":"phone_to_bridge","phonePath":"Pictures/camera.jpg","bridgePath":"photo.jpg","maxBytes":524288,"onOversize":"thumbnail","thumbnailMaxDimension":960}` |

读取媒体图片和截图时，`maxBytes` 优先于 `defaultImageBytes`。要使用常驻 Bridge 的设置，请省略 `maxBytes`，MCP 工具目录不会填入固定上限。两项都省略时，媒体读取默认 1 MiB，截图默认 6 MiB。为在 WebSocket 单条 12 MiB 预算内留出 Base64 和 JSON 空间，内联结果允许 1–8388608 字节。批量调用仍共用 10 MiB 序列化结果预算。更大的原图可走文件传输。

上述图片调用和手机向 Bridge 发送图片都支持 `onOversize`，默认为 `error`。选择 `thumbnail` 时，仅在原图超限后由手机生成 JPEG。`thumbnailMaxDimension` 指定最长边 1–2048 像素，默认 1024。手机保留纵横比，必要时继续降低质量和尺寸。缩略图结果含 `thumbnail: true`、`mimeType: "image/jpeg"`、`width` 和 `height`。指定的目标文件名保持不变。原文件不受影响，超限时不会返回截断内容。视频和 Bridge 向手机传输不支持缩略图。

**分块协议** 沿用已配对的 WebSocket。普通请求获准后，手机发起每次二进制交换。帧头为请求 UUID 的 36 字节 ASCII 和从 0 递增的大端 uint32 序号。手机上传时追加最多 256 KiB 数据，等待 Bridge 回应同一帧头。下载时手机仅发帧头，Bridge 返回相同帧头和数据。空数据块表示结束。手机通过普通 JSON 结果回报大小和摘要，Bridge 校验后再报告成功。若操作结果未知，先检查目标文件，避免重复传输。

### 3. 精简返回与控件定位

使用 `collapseContainers`、`waitForStableMs`、步骤 `waitFor`、`allowClickableParent` 或 `retryOnUiChange` 前，请同步更新 Android 应用和常驻 Bridge，使用 stdio 时也要更新本地客户端。这些选项都可省略，协议版本仍为 1。旧端可能以 `INVALID_ARGUMENT` 拒绝未知参数。请勿删掉前置条件后自动重试操作。

下列五个工具在 MCP（HTTP 和 stdio）单独调用和批量步骤中默认使用 `compact: true`。升级时，读取授权、版本、解锁诊断或完整节点等字段的客户端请显式传入 `{"compact":false}`，批量调用时放在对应步骤的 `args` 中。直连 `/api/call` 保持原有默认值，单独调用返回完整结果，批内默认精简。

| 工具 | 精简内容 |
| :--- | :--- |
| `phone_status` | 仅返回连接状态、暂停标志与 `screen`（离线时仅 `connected: false`）。查授权与 Bridge 工具清单需用 `compact: false`。 |
| `phone_apps` | 保留 `label`、`packageName`（停用时附 `enabled: false`），省略版本信息。默认每页 50 项，把 `nextOffset` 作为下一页的 `offset`，直到不再返回该字段。 |
| `phone_notifications` | 保留包名、时间、标题与正文摘要。 |
| `phone_media` | 省略目录与集合字段，保留 `uri`、名称、MIME、大小与添加时间。 |
| `phone_ui` | 缩短快照编号，省略与根相同的包名、空标签、重复描述与默认布尔值（缺省 `enabled` 为 true，其余缺省为 false），`nodeId` 可直接传给点击与输入。 |

`phone_ui` 的 `query` 按文本、描述或完整资源 ID 做不区分大小写的子串搜索。`actionableOnly: true` 仅保留已启用且可点击、长按、编辑或滚动的节点。每次读屏都会使旧 `nodeId` 失效。

节点包含无障碍服务提供的 `selected`（已选中）、`checkable`（可勾选）、`checked`（已勾选）和 `partiallyChecked`（Android 16 起支持部分勾选）。精简模式省略值为 false 的标志。仅当 `checkable` 为 true 时才解读勾选状态。应用只用颜色或图片表示、未向无障碍服务提供的状态仍需看截图。

可选的 `collapseContainers: true` 会省去没有标签、资源 ID、交互能力或状态的常见布局容器。它保留叶节点，继续检查子节点的授权，省去的容器不占 `maxNodes` 返回名额。默认保留所有匹配节点。

只需要页面文字时，用 MCP 调用 `phone_ui` 并传入 `{"textOnly":true}`，也可用于批次中的读屏步骤。结果包含 `packageName`、`capturedAt`、`truncated`、可选的 `truncationReasons` 和字符串数组 `texts`。按节点遍历顺序依次保留非空文字和描述，同一节点的相同内容只列一次，不同节点的同名内容仍然保留。密码字段显示为 `[redacted]`。

此选项在 MCP 层处理，手机仍按精简模式读取并先应用筛选、等待和 `maxNodes`。仅通过资源 ID 命中的无文字控件不会产生文字条目。需要 `nodeId`、坐标或控件状态时省略 `textOnly`。它不能与 `compact: false` 同时开启。直连 `/api/call` 不接受此选项。

完整快照返回 `truncated: false`。不完整时返回 `truncated: true` 和 `truncationReasons` 数组，可同时包含多个原因。旧手机端可能只返回布尔值。

| 原因 | 含义 |
| --- | --- |
| `maxNodes` | 已达到返回条数上限且仍有节点待检查。可以增大 `maxNodes`（最高 500）或用 `query`、`actionableOnly` 筛选。 |
| `traversalLimit` | 已访问和排队的节点共用 2000 个名额，部分子节点无法入队。 |
| `childLimit` | 单个父节点只检查前 500 个子节点。 |
| `missingChild` | Android 未返回某个子节点。 |

过滤在节点出队后生效，只能缓解 `maxNodes` 限制。其他情况下，空列表不能证明控件不存在。

`phone_tap` 与 `phone_input` 的 `target` 区分大小写，要求与文字、描述或完整资源 ID 精确匹配。已知目标时可直接操作，无需先调用 `phone_ui`。必须具备 `phone_ui` 与操作工具授权及目标应用读写授权，仅匹配预期前台内唯一、已启用、非密码且支持该动作的控件，不回退坐标或焦点。

有些列表项的文字在子控件上，点击动作由外层容器处理。短按可用 `{"packageName":"com.example.app","target":"详情","allowClickableParent":true}`。匹配节点本身可点击时仍点击它，否则只向上找到最近的可点击容器。路径须在同一应用和窗口，连续可见、已启用且不含密码控件。多个有效匹配仍报 `AMBIGUOUS_TARGET`，派发前会重新核验文字和路径。此选项默认关闭，仅可用于指定 `target` 且 `durationMs` 小于 500 的 `phone_tap`。

长度限制：`query` 与 `target` 为 1–200 非空白字符，`nodeId` 为 1–100，输入与写剪贴板的 `text` 上限 10000，均按 **UTF-16 代码单元**计算（如“𠮷”计 2 单元），两端分别校验。

读屏带 `query`、点击或输入带 `target` 时可指定 `waitMs`（0–5000，默认 0）只读等待目标出现；普通 `query` 无命中返回空列表，等待超时或精确 `target` 缺失返回 `UI_NOT_FOUND`。

在 `phone_ui`（可省略 `query`）或指定 `target` 的 `phone_tap`、`phone_input` 中，`waitForStableMs`（1–4999）要求至少一个匹配节点持续稳定。此时 `waitMs` 是包含等待目标出现和稳定时间的总时限，默认 5000 毫秒，必须大于 `waitForStableMs`。例如 `{"query":"保存","waitMs":3000,"waitForStableMs":300}` 等待按钮出现且连续稳定 300 毫秒。

手机只重复读取，使用最后一次快照，动作只派发一次。前台窗口或无障碍内容变化、匹配节点消失、文字、位置或状态变化都会重新计时。判断依据是无障碍事件和匹配到的可见节点，不能保证图片已加载或画面像素不再变化。请搭配能标识目标页面的文字，避免把一直静止的加载页当成目标页。

### 4. 批量调用（`phone_batch`）

`phone_batch` 在一次 MCP 调用和 WebSocket 请求中执行 1–8 步。每步包含 `tool` 与可选 `args`（默认 `{}`）；顶层 `packageName` 为接受包名的步骤提供默认值。支持精简的读工具在批内默认开启 `compact: true`，需要完整数据时可在该步显式传 `compact: false`。

默认 `mode` 为 `sequence`：

```json
{
  "packageName": "com.example.app",
  "steps": [
    {"tool": "phone_open_app"},
    {"tool": "phone_input", "args": {"target": "com.example.app:id/search", "text": "示例", "waitMs": 3000}},
    {"tool": "phone_tap", "args": {"target": "搜索", "waitMs": 1500}},
    {"tool": "phone_ui", "args": {"query": "结果", "waitMs": 3000, "textOnly": true}}
  ]
}
```

上例通过一次 MCP 调用打开应用、填入文字、点击搜索并等待结果文字。已知唯一目标时可直接用 `target` 和 `waitMs`。目标不确定时先用 `phone_ui` 观察，拿到新的 `nodeId` 后再决定下一步。

顺序步骤可在 `args` 外设置 `waitFor`。例如下面的步骤等到“编辑资料”出现且连续稳定 300 毫秒，才会点击“保存”。

```json
{
  "tool": "phone_tap",
  "waitFor": {"target": "编辑资料", "waitMs": 3000, "waitForStableMs": 300},
  "args": {"packageName": "com.example.app", "target": "保存"}
}
```

`waitFor` 在 `delayMs` 之后、步骤派发之前读屏，需要 `phone_ui` 和对应应用读取授权。检查步骤的 `packageName`，省略时使用批次包名，两者均无则检查当前前台应用。`target` 要求精确、唯一、已启用的可见标签或资源 ID，无需可点击。也可改用 `query` 匹配任意一个子串，或仅传 `waitForStableMs` 等待页面稳定。密码控件不参与匹配。默认只检查一次，传 `waitMs` 可限时轮询，指定稳定时间时沿用上文的时限规则。

条件未满足时返回该步错误及已完成的结果，不执行该步和后续步骤。条件检查不额外占用步骤或返回节点，会使该步和后续步骤的旧 `nodeId` 失效。即使页面稳定，固定坐标也可能与预期控件不符，有明确目标时优先使用 `args.target`。

- **预检与逐项核验**：Bridge 与手机在执行前校验全部参数；手机先检查整批工具与显式包名授权，每步执行时再次校验授权、暂停、连接与剩余期限。不支持嵌套调用，也不包含 `phone_lock` 与 `phone_unlock`。批内若已有读屏或操作步骤，后续步骤不能使用先前获取的 `nodeId`（请改用 `target`）。
- **`sequence` 模式**：遇首个错误停止，不回滚已完成动作；各步可在 `args` 外指定 `delayMs`（0–5000），全批共用原请求截止时间。
- **`parallel` 模式**：仅限互不重复的读工具，不含操作、`delayMs` 或 `waitFor`。通过预检后，单项读取失败仍会返回其余项结果。
- **二进制与体积预算**：每批最多含一次二进制读取（`phone_screenshot` 或 `phone_media_read`），序列化结果累计上限 10 MiB（超限返回 `RESULT_TOO_LARGE`）。MCP 对二进制内容块单独输出一次，文本元数据中省略 Base64。
- **返回结构**：全部成功时 `data.results` 按输入顺序返回各步 `{ok, data}`；运行时失败则顶层 `ok: false`（MCP 标记 `isError`），`error.step`（从 1 计数）与 `error.results` 保留已执行部分的结果，操作结果不明时附带 `outcomeUnknown: true`。

### 5. 执行路径与状态字段

完整 `phone_status` 通过 `appMode` 说明 `apps` 含义（条目的 `read` / `operate` 为生效权限）：

| `appMode` | `apps` 内容 | 未列出的应用 |
| :--- | :--- | :--- |
| `allowlist`（或旧版缺省） | 白名单逐项设置 | 默认拒绝 |
| `blocklist` | 受限应用条目 | 默认允许读取和操作 |
| `yolo` | `{}`（两份名单均不生效） | 允许读取和操作 |

该模式统一覆盖窗口、控件、通知与应用启动；桥自身界面和无法核实归属的窗口始终拦截，两级暂停、工具开关、系统权限及独立解锁授权照常生效。

坐标点击/长按、滑动、无节点输入、返回及按键优先使用非 Root Shizuku 受限 ADB 通道（shell UID 2000），动作开始前不可用时回退无障碍；节点操作、无法安全编码的多行输入及已开始但结果不明的动作不会换路重放。`phone_status.permissions` 同步报告 `adbInput`、`notificationAccess`、`mediaImages` 与 `mediaVideos` 可用状态。

完整 `phone_status` 还包含 `batch: { maxSteps, parallelReads }` 与 `bridge: { version, protocol, supportedTools }`；手机离线时仍返回 `connected: false` 与 `bridge`。

`unlock.lastAttempt` 为 `null` 或包含七个固定字段：`stage`（`checking`、`waking`、`waiting_for_bouncer`、`waiting_for_keyguard`、`revealing`、`preflight`、`entering_credential`、`verifying`）、`outcome`（`RUNNING`、`SUCCESS` 或错误码）、`systemDismiss`（`not_requested`、`wake_only`、`system`）、`revealAttempted`、`credentialAttempted`、`reveal`（`none`、`accessibility`、`shizuku`、`shizuku_failed` 或 `shizuku_failed_accessibility`）与 `reason`（`none`、`unrecognized`、`container_unavailable`、`entry_unavailable`、`entry_not_protected`、`entry_not_editable`、`entry_not_focused`、`password_unmappable`、`entry_not_empty`、`entry_empty_state_unknown`、`digit_control_unavailable`、`confirm_control_unavailable`、`auto_confirm_unverified`、`password_action_unavailable`、`pattern_bounds_invalid`、`back_control_missing`、`back_control_hidden`、`back_control_disabled`、`back_control_ambiguous`、`back_control_not_actionable`）。仅保存在进程内存中，关闭解锁授权或解除配对时清空。

> **坐标换算**：
> 所有触摸与手势坐标均采用主屏物理像素（0 起始，需落在屏幕及目标窗口范围内）。`phone_screenshot` 可能等比缩放，并返回 `displayWidth`、`displayHeight`、图片宽高 `width` / `height` 及 `scaleX = width / displayWidth`、`scaleY = height / displayHeight`：
> - `实际 X = round(x / scaleX)`
> - `实际 Y = round(y / scaleY)`

#### 无障碍服务

手机在线时，`phone_status({"compact":false})` 的 `accessibility` 对象分别报告系统开关 `enabled`（无法读取时为 `null`）、实际连接 `connected` 和当前状态 `state`。原有布尔值 `permissions.accessibility` 与 `accessibility.connected` 一致。顶层 `connected` 只表示 Bridge 在线。旧版手机可能省略 `accessibility`。

| `accessibility.state` | 含义与处理 |
| --- | --- |
| `CONNECTED` | 服务已连接，工具仍会检查授权与暂停状态。 |
| `DISABLED` | 请在系统设置中开启「手机工具桥」的无障碍服务。 |
| `ENABLED_BUT_DISCONNECTED` | 开关已开启，服务尚未连接。稍后再查，若持续断开，请检查其他自动化工具或关闭再开启服务。 |
| `SETTING_UNREADABLE` | 服务未连接，也无法读取开关。请在系统设置中检查服务状态。 |

无障碍服务不可用时，`error.code` 保持 `ACCESSIBILITY_UNAVAILABLE`。若调用开始时服务未连接，`error.reason` 对应上表中的三种未连接状态。若调用期间服务断开，`error.reason` 为 `DISCONNECTED_DURING_OPERATION`，可能已生效的操作附带 `outcomeUnknown: true`。批量调用在失败步骤和顶层错误中保留原因。恢复后先核对实际结果并确认是否继续，禁止自动重放。中断原因只属于该次调用。

---

## 五、响应、取消与错误体系

### 1. 结果消息格式
**成功**：
```json
{
  "type": "result",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "result": {
    "ok": true,
    "data": {
      "accepted": true,
      "path": "accessibility"
    }
  }
}
```
> `accepted: true` 表示系统已接受动作。需要确认结果时，用 `phone_ui` 或 `phone_screenshot` 核实界面变化。点击、滑动、输入、返回及按键的 `path` 表示实际执行通道，无障碍为 `accessibility`，Shizuku 输入为 `adb`。通过 Shizuku 启动应用时为 `shizuku`。

**失败**：
```json
{
  "type": "result",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789",
  "deviceId": "00000000-0000-0000-0000-000000000000",
  "result": {
    "ok": false,
    "error": {
      "code": "APP_DENIED",
      "message": "未授权访问目标应用：com.example.app"
    }
  }
}
```

### 2. 取消与防重放
Bridge 超时或调用方中断时会发送取消帧：
```json
{
  "type": "cancel",
  "id": "e2a1b3c4-d5e6-7890-abcd-ef0123456789"
}
```
- 手机端在暂停、修改授权、解绑或断网时立即丢弃排队中的待执行请求。
- 若动作已交给 Android 底层但断连导致确认丢失，错误返回会标记 `outcomeUnknown: true`。
- **禁止重放**：Bridge 与手机端在网络重连后都不会重新发送或执行先前的变更请求。

### 3. 标准错误码速查

| 错误码 | 说明 |
| :--- | :--- |
| `PHONE_OFFLINE` | 手机未连接到 Bridge。 |
| `BRIDGE_UNAVAILABLE` | Bridge 服务内部异常或转发失败。 |
| `TOOL_NOT_SUPPORTED_BY_BRIDGE` | 运行中的 Bridge 未注册此工具，需更新并重启常驻服务（兼容识别旧 Bridge HTTP 400 `Unknown tool`）。 |
| `BRIDGE_AUTH_FAILED` | Harness Bearer 凭证被拒（HTTP 401）。 |
| `BRIDGE_ACCESS_DENIED` | Host、Origin 或访问策略被拒（HTTP 403）。 |
| `BRIDGE_ENDPOINT_NOT_FOUND` | 请求路径不存在（HTTP 404）。 |
| `BRIDGE_PROTOCOL_ERROR` | 工具返回格式异常；若 `outcomeUnknown: true` 则不要重试。 |
| `INVALID_ARGUMENT` | 参数类型、范围或组合无效。MCP 预检在派发前拒绝整次调用，最多提示三个字段。批次提示中的步骤与 `error.step` 均从 1 计数。 |
| `ACTION_UNAVAILABLE` | 当前节点或焦点不支持该动作。 |
| `TIMEOUT` | 请求超过截止时间未返回。 |
| `CANCELLED` | 排队期间被显式取消或被暂停/用户事件中断。 |
| `EXPIRED` | 请求到达手机端时已超过 `expiresAt`。 |
| `REPLAY_REJECTED` | 请求 ID 重复，拒绝再次执行。 |
| `BUSY` | 手机端请求队列已满（最多 8 个）。 |
| `PAUSED` | 手机端开启了“暂停全部访问”。 |
| `OPERATIONS_PAUSED` | 手机端开启了“暂停操作”（读取类请求仍可执行）。 |
| `CAPABILITY_DENIED` | 对应工具权限开关未开启。 |
| `APP_DENIED` | 目标应用、可见窗口或控件所属应用未授权，或目标为桥自身界面。 |
| `APP_CHANGED` | 动作派发前预期前台应用发生切换。 |
| `RESULT_TOO_LARGE` | 批量返回数据超过 10 MiB 上限。 |
| `UI_NOT_FOUND` | 未找到精确目标，或 `waitMs` 等待超时。 |
| `UI_UNSTABLE` | 等待超时时有匹配节点，但未能连续稳定指定时长。 |
| `UI_CHANGED` | 读屏、截图或步骤条件核验期间界面已变。请先重新确认当前页面。 |
| `AMBIGUOUS_TARGET` | 命中多个控件，需读屏后改用 `nodeId`。 |
| `UI_TRUNCATED` | 遍历不完整，无法验证唯一性。请读屏后选用当前 `nodeId`。 |
| `STALE_NODE` | 界面变化导致 `nodeId` 失效。 |
| `PERMISSION_REQUIRED` | 缺少所需的 Android 运行时权限（如定位权限）。 |
| `BACKGROUND_LOCATION_REQUIRED` | 缺少“始终允许”后台定位权限。 |
| `CLIPBOARD_UNAVAILABLE` | 剪贴板为空或系统拒绝后台读取；后台读取可启用并授权 Shizuku。 |
| `MEDIA_PERMISSION_REQUIRED` | 缺少或已撤销对应图片/视频系统读取权限。 |
| `MEDIA_NOT_FOUND` | 规范 URI 所指的媒体条目不存在或已删除。 |
| `MEDIA_TYPE_UNSUPPORTED` | 媒体 MIME 无效，或与图片/视频集合不匹配。 |
| `MEDIA_TOO_LARGE` | 已知大小时消息包含媒体声明的字节数和本次上限。流式读取超限时仅报告上限。 |
| `FILE_TRANSFER_DISABLED` | 请先配置 Bridge 专用收发目录 `transferDir`。 |
| `FILE_FOLDER_REQUIRED` | 手机未选择可读写文件夹或已失去授权。 |
| `FILE_NOT_FOUND` / `FILE_EXISTS` | 请检查源文件、父目录或改用未占用的目标文件名。 |
| `FILE_TOO_LARGE` / `SCREENSHOT_TOO_LARGE` | 文件或截图超过生效的字节上限。 |
| `THUMBNAIL_UNAVAILABLE` | 图片解码失败或无法生成符合上限的 JPEG。 |
| `FILE_UNAVAILABLE` / `FILE_CLEANUP_FAILED` | 请检查目录权限、剩余空间及临时文件。 |
| `MEDIA_UNAVAILABLE` | 媒体 provider 或内容暂不可读。 |
| `ACCESSIBILITY_UNAVAILABLE` | 无障碍服务不可用或调用中断。参见[无障碍服务](#无障碍服务)中的 `error.reason`。 |
| `DEVICE_LOCKED` | 设备处于锁屏状态，常规界面工具拒绝访问。 |
| `USER_UNLOCK_REQUIRED` | 需人工解锁（如重启首解、生物识别、未配置本地凭据或输入框已有内容）。 |
| `LOCAL_CREDENTIAL_UNAVAILABLE` | 本地凭据无法解密或格式失效，需重新配置。 |
| `UNLOCK_UNSUPPORTED` | 系统锁屏样式、节点或窗口状态无法安全识别，需手动解锁。 |
| `UNLOCK_UI_UNAVAILABLE` | 手机已亮屏但未识别出系统验证键盘，未输入凭据。 |
| `UNLOCK_INTERRUPTED` | 系统拒绝输入或锁屏状态中途变化，已停止输入。 |
| `UNLOCK_FAILED` | 单次本地输入未确认成功，已锁定自动重试。 |
| `UNLOCK_RETRY_BLOCKED` | 上次输入未确认成功，需先在手机端核对后重新允许尝试。 |
| `UI_UNAVAILABLE` | 无障碍服务未能获取当前界面节点树。 |
| `WINDOW_UNAVAILABLE` | 检测到安全窗口、密码键盘或未授权的系统浮层。 |
| `SCREENSHOT_UNAVAILABLE` | 系统拒绝截屏（如位于安全受保护界面）。 |
| `LOCATION_UNAVAILABLE` | 定位服务关闭或超时无法获取位置。 |

---

## 六、Harness / Agent 接口

1. **`POST /mcp`**：基于官方 MCP SDK 的 Streamable HTTP 接口（`Authorization: Bearer <harnessToken>`；无状态，GET/DELETE 返回 `405 Method Not Allowed`）。
2. **`phone-bridge mcp --config <file>`**：本地 `stdio` 适配器，通过本机回环转发至运行中的 `serve` 服务。
3. **`POST /api/call`**：直接调用入口（用于调试，Body 为 `{"tool":"phone_status","args":{}}`，需 Harness 鉴权）。
4. **`GET /admin/status`**：返回设备在线状态、配对设备元信息（不含密钥）及 `bridge: {version, protocol, supportedTools}`。
5. **`GET /health`**：基础存活探针，返回 `{ok, protocol, version}`。

> **安全过滤**：Bridge 校验 HTTP 请求及 WebSocket 升级中的 `Host` 与 `Origin`，拒绝非法域名或跨站调用。
