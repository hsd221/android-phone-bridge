# 测试与设备验收记录

> **记录时间**：2026-10-27 至 2026-11-12
> **注意**：本地模拟器或 CI 测试全绿代表代码逻辑与协议闭环符合预期，但不能直接推断为所有实体手机（尤其是不同厂商深度定制的 Android ROM）均已完美兼容。实机兼容性需单独验证并记录。

---

## 一、自动化测试与执行命令

在提交代码或发布前，可以通过以下命令跑完所有静态检查、单元测试与集成测试：

### 1. 全量检查命令
```sh
# 依赖安装与类型检查
npm ci
npm run check

# 执行 Bridge 服务端测试
npm test
npm run build

# 执行 Android 原生端单元测试、Lint 与打包构建
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :demo:assembleDebug
```

正式构建还需执行 `./gradlew :app:lintRelease :app:assembleRelease`，签名环境变量见部署文档。交付前核对 APK 的版本、证书、非调试标志与附件 SHA-256；测试夹具仅编入独立测试 APK。

### 单文件程序与容器验证

使用 Node.js 22 构建当前系统和 CPU 架构的独立可执行程序，再运行隔离冒烟测试：

```sh
npm run package:binary
node scripts/smoke-binary.mjs

docker build -t phone-bridge:local .
node scripts/smoke-container.mjs phone-bridge:local
```

单文件冒烟测试把程序复制到没有 `node_modules` 的临时目录，并从子进程 `PATH` 中移除 Node.js，验证初始化防覆盖、启动、配对码续期与重放拒绝、设备凭据散列、重启保留身份、stdio MCP 和撤销。容器测试使用独立名称、临时卷及随机宿主端口，验证非 Root、只读根文件系统、健康检查、配对与删除重建容器后的配置和身份持久化；结束时清理测试容器及卷。它们不使用现有实例的配置或配对身份。

常规 CI 在 Linux x64 与 Windows x64 运行单文件测试，在 Linux x64 运行容器测试。`distribution.yml` 工作流支持手动触发或在推送 `v*` 标签时运行，另构建 Linux arm64 程序和 amd64/arm64 多架构镜像：将版本镜像推送到 `ghcr.io/hsd221/android-phone-bridge`（仅稳定版标签 `vX.Y.Z` 会同时更新 `:latest`），并将三平台程序、OCI 镜像包及 `SHA256SUMS` 保存到 Actions artifacts，不会自动创建 GitHub Release。每个二进制由对应架构 Runner 执行冒烟测试，构建成功不能替代运行验证。

### 2. 测试覆盖内容
- **Bridge 服务端测试**：
  - 测试套件会在本地临时启动真实 HTTP 与 WebSocket 监听；
  - 使用官方 MCP SDK 客户端分别走 Streamable HTTP 与 stdio 发起请求；
  - 覆盖场景：一次性配对码、凭据持久化与单向撤销、Harness/手机身份隔离、Host/Origin 校验、请求参数校验、超时取消、迟到响应丢弃、断线不重放等。
- **Android JVM 单元测试**：
  - 脱离模拟器快速验证手机端的核心安全逻辑；
  - 覆盖场景：默认拒绝策略、读取/操作权限分权、两级暂停逻辑（暂停操作 vs 暂停全部）、设备凭据存储、请求去重、超时判断与时钟偏差容忍。

---

## 二、Android 模拟器端到端自动化闭环

针对完整的调用链路，项目提供了自动化模拟器端到端测试脚本。脚本会自动安装 APK、配置无障碍与测试权限、启动 Bridge 并通过 MCP 客户端跑通完整交互流程。

> ⚠️ **运行前提**：  
> **模拟器测试脚本仅允许在专用、干净的测试模拟器上运行**。脚本要求显式传入 `emulator-*` 编号，执行中会重置应用数据并注入模拟定位，**严禁在个人日常使用的手机上运行**。

### 1. 运行常规端到端闭环
在已启动 Android 15 (API 35) 官方 x86_64 模拟器的情况下执行：

```sh
# 基础端到端闭环测试（覆盖权限 UI、状态刷新、UI感知、手势交互与断网重连自愈）
npm run test:android -- emulator-5554

# 包含 Shizuku 增强路径的完整闭环测试（需模拟器内已安装并启动 Shizuku）
npm run test:android -- emulator-5554 --shizuku
```

- **权限管理专项测试 (`PermissionManagementTest`)** 包含六项测试，覆盖应用搜索、多选、旋转、批量设置、一键全开、系统输入法、授权模式切换、名单恢复和通知过滤。传入 `--shizuku` 后，脚本还会在专用模拟器上授予 Shizuku 运行时权限，验证能搜到至少一个常规列表不可见的包。测试结束后清理测试配置。
- **断网恢复自愈验证**：测试过程中会自动切断模拟器的 Wi-Fi 与数据网络，并在稍后恢复，验证 APK 在不重新打开页面的情况下能够自动重新连接 Bridge 并继续响应后续的 MCP 调用。
- **交互设计回归 (`DesignImprovementsTest`)**：在独立测试 APK 中构造“不可见容器 → 可见虚拟控件”，通过真实 MCP 验证子节点读取及节点动作；同时覆盖节点与坐标长按、HOME/BACK/ENTER/TAB、截图实际缩放比例、包名变化、逐应用操作授权与暂停拒绝。测试仅在显式选择的专用模拟器上执行，并拒绝接管已有手机配对身份。

### 2. 开机冷启动恢复测试
```sh
npm run test:android:boot -- emulator-5554
```
- 该脚本在模拟器注入测试配置后直接触发 `adb reboot` 重启系统；
- 重启后在**完全不打开主 APK 界面**的前提下（仅模拟用户解锁了无 PIN 密码的测试机），由主机端独立的 MCP 客户端发起轮询，验证 `BootReceiver` 能否在后台拉起 `BridgeService`、通过 Keystore 自动恢复连接，并验证无障碍、定位前台服务及后台拉起测试应用的能力。

---

## 三、自动化覆盖与验证范围

| 检查项 | 环境与范围 | 执行入口 |
| :--- | :--- | :--- |
| Bridge 类型检查、构建与 MCP 集成 | Node.js 22；Ubuntu / Windows；HTTP 与 stdio、旧 Bridge 错误分类、版本与工具发现、严格参数及结果未知标记 | `npm run check`、`npm test`、`npm run build` |
| Android JVM | JDK 17 / Gradle 8.11.1；权限、请求门禁、本地凭据、版本比较与调用状态 | `:app:testDebugUnitTest` |
| Android Debug / Release | compileSdk 36 / targetSdk 35；两种构建及 Lint，独立测试 APK 和 Demo APK | `:app:lintDebug`、`:app:lintRelease`、`:app:assembleDebug`、`:app:assembleRelease` |
| 模拟器 MCP 与界面 | API 35、36、36.1；权限管理、调用通知、自动更新、读屏、截图、手势、输入、授权拒绝与断网恢复 | `npm run test:android -- <serial>` |
| 新增交互设计 | 不可见父节点的可见后代、节点与坐标长按、四种按键、缩放比例、实际前台及暂停授权 | `DesignImprovementsTest`（由 smoke 脚本启动） |
| 冷启动与本地解锁 | API 35 专用模拟器；重启后台恢复及本地合成锁屏凭据 | `test:android:boot`、`test:android:unlock` |
| 非 Root Shizuku | API 35 专用模拟器，shell UID 2000；本地解锁、固定输入通道、断连与降级边界 | `test:android:unlock:shizuku` |
| 剪贴板与媒体内容 | API 35 专用模拟器；真实 UID 2000 后台剪贴板、Android 媒体权限、独立授权、大小限制及 MCP 二进制内容 | `test:android:data` |
| 交付 APK | 版本与递增 versionCode、原证书兼容、非调试标志、无测试夹具或运行配置、远端附件 SHA-256 | 发布前本地包审计及发布后重新下载核验 |

具体提交的执行结果见仓库 [GitHub Actions](https://github.com/hsd221/android-phone-bridge/actions)。Lint 通过表示未发现阻止构建的错误，不代表没有警告；SDK、依赖及兼容性警告仍按实际报告记录。

新增交互功能的自动化验证使用独立模拟器和合成内容。本版未重新执行物理真机回归，尚不能据此确认 HyperOS 等厂商系统的全部行为、长期休眠与切网恢复；Windows 11 本地真机部署也需要实际设备验证。

> **CI 说明**：远程 GitHub Actions 构建环境显式指定 `platform-tools`、`platforms;android-35`、`platforms;android-36` 及 `build-tools;35.0.0`。Bridge 在 Ubuntu 与 Windows 上检查；Android 检查 Debug/Release 构建与 Lint，模拟器矩阵为 API 35、36、36.1，API 35 还执行开机恢复、本地解锁、非 Root Shizuku 及剪贴板与媒体内容专项。

---

## 四、物理真机人工验收标准步骤

如果你拿到了一台物理 Android 手机准备接入使用，建议按照以下 10 步进行功能验收：

1. **服务启动与配对**：按照部署说明启动 Bridge 并接入 MCP Harness；在 Bridge 生成配对码，安装主 APK 并输入配对码完成初次绑定。
2. **默认安全策略校验**：在未开放任何工具权限前，通过 Harness 调用 `phone_status` 确认基础诊断工具正常可用（该工具豁免工具权限限制）；随后调用 `phone_location`、`phone_ui` 等工具，确认请求被手机端以 `CAPABILITY_DENIED` 拦截。
3. **系统权限与工具开启**：在手机端按需开启逐项工具、无障碍服务、精准定位及前台通知权限；对于 Android 15 或厂商深度定制系统，根据报错提示将桌面 Launcher（如 `com.android.launcher3` 或厂商桌面）及系统状态栏（`com.android.systemui`）加入可见白名单。
4. **独立测试应用交互校验**：安装附带的 `demo-debug.apk`，在权限管理中赋予其读取与操作权限。通过 Agent 执行：打开应用 ➔ 读取 UI 树 ➔ 在输入框写入文本 ➔ 模拟点击确认按钮 ➔ 重新读取界面核对内容。
5. **安全边界拦截校验**：在手机切换至未授权应用、弹出输入法软键盘或处于受保护界面（包含密码输入）时尝试截屏或点击，确认操作被防御性拒绝。
6. **随时暂停控制**：在手机端通知栏点击“暂停操作”，确认 Agent 的读取请求正常但写操作被拒；点击“暂停全部”，确认除基本状态诊断外所有工具均被拒绝。
7. **复杂网络切换与防重放**：在 Agent 执行长时间或排队操作过程中人为断开手机 Wi-Fi 或切换至蜂窝网络。确认未完成的变动指令不会在重新连通后被盲目重放。
8. **解绑机制验证**：在手机端点击“解除配对”，确认原有连接立即关闭且历史凭证无法再次建立连接；在离线状态下解绑，验证设备侧即刻切断本地一切外部访问。
9. **可选 Shizuku 增强测试**：在设备上配置好 Shizuku，通过手机端开启增强开关，验证 `phone_status` 是否正确报告 UID 2000，以及通过 Shizuku 调起应用的路径。
10. **多机型兼容性记录**：记录当前测试设备的具体型号、ROM 版本、耗时表现及系统电池优化设置，为后续机型适配积累数据。

---

## 五、当前系统边界与说明

1. **不越权**：系统坚决不使用任何 Root 提权漏洞、不开放通用 Shell 终端入口、不支持后台静默爬取短信相册或跨应用读取私有数据库。
2. **依赖无障碍可见性**：UI 树解析完全基于系统的 Accessibility API，若目标应用对无障碍隐藏了节点或处于安全受控状态，Agent 将无法感知该区域。
3. **无障碍非事务性**：Android 系统的原生手势调度是非事务性的，一旦指令派发给系统底层便无法物理撤回。在将敏感 App 纳入白名单前，建议先在测试 App 中充分验证。
4. **定制 ROM 的后台机制**：由于各大厂商对后台进程、自启动与省电策略的限制差异巨大，物理真机若要保持长期后台可用，必须由设备使用者在系统设置中手动开启“允许自启动”并关闭“电池激进优化”。

## 六、0.2.0 前端增量验收

前端使用原生 Kotlin Views，采用“连接 / 访问 / 设置”导航。组件接口见 [ANDROID-UI.md](ANDROID-UI.md)。以下是本次在 API 35 专用模拟器上完成的验证，前文的真机记录属于先前版本，本次未重新进行实体手机或厂商 ROM 验收。

- **权限回归 3 组**：批量修改原子性、跨搜索/旋转选择、全开覆盖范围及暂停状态保留、系统权限返回刷新与通知类别关闭检测。
- **前端行为 6 组**：空字段和 HTTP 校验、内联错误及无障碍错误语义；导航/地址旋转恢复与一次性码不保存；在途配对跨重建及失败后重试；暂停/逐项工具权限保存与外部状态同步；手动包名、自身包拒绝、单应用取消/保存；按压、取消、辅助功能点击与移除动画。
- **应用更新**：`AppUpdatesTest` 验证语义版本比较、预发布选择、主应用附件与下载地址限制，以及无凭据的公开请求和错误处理。`AppUpdateUiTest` 随常规模拟器闭环执行，覆盖打开应用自动检查、后台返回重新检查、旋转与应用内导航去重、新版提示与稍后/取消、后台完成后的待显示提示、手动重试、退出取消，以及下载和发布页的浏览器 Intent。instrumentation 通过 Activity 生命周期夹具注入响应并拦截下载 Intent，不实际联网下载或安装 APK；开机恢复脚本中 instrumentation 结束后的普通准备启动仍走正常自动检查，不依赖其检查结果。
- **真实 Bridge 闭环**：通过主页面实际填写并点击配对，立即重建页面，随后验证 MCP 定位、读屏、截图、交互、权限拒绝、暂停、断网恢复与解绑取消/确认。
- **布局矩阵 8 组**：默认约 411dp 的浅色/深色；320×640dp、字号 1/1.5/2；640×360dp 横屏、字号 1/2；默认尺寸搜索键盘展开。每组检查列表至少 80dp，实际滚到应用行，再返回选择、批量、全开和添加入口操作。
- **动效**：触摸首帧提供反馈、移出/取消不触发动作，键盘与辅助功能点击不触发缩放；Android 移除动画开启后保持静态反馈。

`npm run test:android -- emulator-5554` 包含权限、前端行为与真实 MCP 闭环。前端测试类另有一个默认跳过的渲染采集用例，因此普通运行报告为 7 个测试（6 个行为用例与 1 个跳过的采集用例）。

## 七、0.3.0 本地解锁验收

专项使用独立测试模拟器，运行命令为 `npm run test:android:unlock -- emulator-5554`。脚本只允许 `emulator-*`，会清除测试应用数据，并临时设置、移除模拟器内生成的合成锁屏凭据；不得用于个人设备。合成凭据只在模拟器本地生成与使用，不作为 Bridge 参数传输。

已在 AOSP Android 15 / API 35 模拟器完成：无密码消锁、数字 PIN、文字密码与九宫格图案的真实 MCP 解锁；默认拒绝、独立授权、两级暂停、普通全开不启用解锁；凭据密文存储、安全配置页、重建不恢复输入草稿、解绑清除；错误凭据的一次输入与取消后持久阻止重试、手动解锁不自动解除阻止、本地恢复后再次解锁。Bridge 测试另行验证拒绝凭据参数、操作类 MCP 标记、断线不重放与取消结果。

测试 APK 内的独立包无障碍覆盖窗口与凭据区域相交时，解锁在任何输入前被拒绝，不写入尝试标志；移除覆盖窗口后可正常解锁。测试夹具不进入交付的主 APK。

0.3.0 发布前的成功结果仅覆盖上述 AOSP 镜像，不代表实体手机、MIUI/HyperOS 或其他厂商 ROM、图案以外的自定义锁屏与生物识别硬件的兼容性。后续实体设备首测见下一节。指纹、人脸和重启首次解锁由用户在系统界面完成；未识别的锁屏保持手动解锁路径。

## 八、0.3.0-pre.2 验证界面展示回归

0.3.0-pre.1 在一台实体设备的首次锁屏测试中仅成功亮屏，返回 `UNLOCK_UNSUPPORTED`，未开始 PIN 输入。用户观察到仍为锁屏壁纸、未出现数字键盘。0.3.0-pre.2 增加核对系统窗口后的单次本地上滑。随后在 HyperOS 设备复验时仍只亮屏，约三秒后返回 `USER_UNLOCK_REQUIRED`；状态确认未开始凭据输入。原验证只记录结果码，无法从该次证据唯一确定是系统消锁取消还是输入框预检查拒绝；上述两个版本均没有实体设备解锁成功的验证结果。

`npm run test:android:unlock -- emulator-5554` 同时运行 `UnlockTest` 与 `UnlockBouncerTest`。pre.2 的后者在进程内禁止自动系统消锁以稳定复现仅壁纸状态，再验证 PIN、密码和图案均通过一次上滑展示控件并完成本地解锁。测试还覆盖：上滑前后取消或暂停均不输入凭据、不写入尝试标志；已有 PIN 键盘时不额外上滑；相交第三方无障碍覆盖窗口及未知锁屏前台窗口在手势前被拒绝。测试设置不通过 Intent、偏好或 MCP 暴露。

测试还发现临时唤醒窗口结束后，无障碍窗口根可能短暂为空。实现会在两秒内只读等待可核验的系统窗口，保留窗口大小、系统归属和相交覆盖检查；超时不会按猜测坐标滑动。上述新增分支已在 AOSP API 35 模拟器通过，厂商真机仍需安装修复包后验证。

## 九、0.3.0-pre.3 默认唤醒路径与取消回归

`UnlockBouncerTest` 直接使用正式代码的默认路径，移除 pre.2 中控制系统消锁的测试参数。测试检查配置本地凭据后选择仅唤醒窗口，PIN、密码、图案各通过一次核验后的上滑展示控件；未配置凭据时保留系统消锁，无安全锁的系统消锁也由原 MCP 闭环检查。

已有系统验证界面时不再打开临时窗口，避免已有输入被隐藏或清空。回归检查调用前已存在的部分 PIN、密码输入保持原样且被拒绝，空键盘可直接使用；唤醒窗口的返回键与本地取消按钮、请求取消、暂停均在后续凭据动作前停止。原有相交窗口、未知前台窗口与失败后持久阻止重试检查继续保留。

pre.3 的 `phone_status.unlock.lastAttempt` 回归限制为五个固定状态字段，检查成功、失败、取消、输入前拒绝和解除配对后清空；不输出合成凭据、节点或屏幕文本。

pre.3 安装后在 Redmi K70 / HyperOS 3.0.307 进行一次实体测试，确认使用 APK 0.3.0 / versionCode 6。手机从灭屏进入 PIN 面板，但预检查返回 `UNLOCK_UNSUPPORTED`，`credentialAttempted=false`，未开始输入，也未触发重试阻止。该版本的固定状态只能确定停止在预检查，不能唯一定位具体控件；仍没有该实体设备解锁成功的验证结果。

## 十、0.3.0-pre.4 自动确认 PIN 检查

新增的布局模型单测覆盖已核对的 MIUI 空键盘、缺少 Back、可见 Delete、缺键与重复键、不可点击数字、不精确或与键标识不符的数字标签等接受和拒绝边界。单次输入执行器单测使用合成值与假的动作适配器，检查自动确认不派发 Enter、显式确认仅一次、已解锁或中途解锁时早停，以及取消、撤权、动作失败或适配器拒绝后的停止与不重放。输入状态检查还覆盖系统在前缀自动验证后清空输入的情况，确保本地配置余下数字不会在重置后的键盘上继续输入。

两套 AOSP 解锁回归继续覆盖 PIN、文字密码、图案、无凭据系统消锁、已有部分输入、相交覆盖窗口、取消与持久重试阻止，并将最近尝试状态限制为六个字段和固定 `reason` 枚举。这些测试不伪造系统窗口归属，也不修改正式代码的信任检查。AOSP 镜像不能代替 MIUI 的自动确认键盘；新增自动确认分支的验证范围为模型与执行器单测。pre.4 安装后在 Redmi K70 / HyperOS 3.0.307 的单次实体测试仍停在输入前：`USER_UNLOCK_REQUIRED`、`reason=entry_empty_state_unknown`、`credentialAttempted=false`。这能定位到 Back 空态证明未通过，不能断言该控件在实际 ROM 中不存在。

## 十一、Shizuku 本地输入与授权保持回归

```sh
npm run test:android:unlock:shizuku -- emulator-5554
```

这个独立专项仅接受 `emulator-*`，会重置测试应用数据，并在模拟器内生成、设置和移除合成锁屏凭据。脚本下载固定版本 Shizuku 13.6.0 并核验 SHA-256，或使用 `PHONE_BRIDGE_SHIZUKU_APK` 指定的同一校验值缓存。只启动 shell UID 2000 的真实 Shizuku 服务，拒绝接管已有服务；不使用 Root，不可在个人设备运行。

`ShizukuUnlockTest` 要求 PIN、文字密码和图案的成功结果为 `path=shizuku`，不能以无障碍 fallback 充当通过。它还检查已有部分 PIN 不被改动、输入前拒绝不写尝试标志、实际输入后 Binder 死亡会中断并保留持久重试阻止、Shizuku 服务断开后在增强开关仍开启时可走无障碍，以及结束后恢复临时无障碍标志。专项通过模拟器运行时授权和测试 APK 内的 Shizuku 辅助配置、清理合成凭据；产品 shell 场景期间，插桩不创建自己的 UiAutomation 连接。测试仅在关闭所有产品 shell 会话及停止 Shizuku 后，使用插桩自动化执行无障碍 fallback 场景与清理。测试辅助命令入口不进入交付的主 APK。

JVM 路由测试另行检查连接和预检阶段不可用时只回退一次，先关闭旧会话再核验新窗口；安全拒绝、暂停、取消和非连接错误不触发回退。原有 `UnlockTest` 检查保存有效或无效凭据、重建设置页后保留开启状态，关闭状态下保存也不会擅自开启授权。原无障碍、覆盖窗口、失败 latch 与暂停回归继续由既有两套解锁测试运行。

上述测试覆盖标准 AOSP 与真实 Shizuku 传输，不能证明 Redmi K70 / HyperOS 3.0.307 的布局兼容性；新包的该设备成功路径仍需单独真机验证。

## 十二、PIN 空态控件标识兼容

pre.5 在 Redmi K70 / HyperOS 3.0.307 上的一次授权测试返回 `USER_UNLOCK_REQUIRED`、`reason=back_control_missing`、`credentialAttempted=false`。屏幕被唤醒但双锁保持锁定，未开始输入凭据。该结果证明在所读取的系统窗口中未查到旧 `back_button` 标识，不能证明屏幕上没有返回按钮。Shizuku 当时连接可用，但失败诊断没有传输路径字段，不能据此断言实际预检由 Shizuku UserService 完成。

后续对公开系统实现的只读核对发现：较新的 MIUI [`KeyguardPinViewController`](https://github.com/ymdzq/k60_statusbar_lyric/blob/535d7a3b2c61ced49f76b6da555676570fd46443/MiuiSystemUI_decompile_xml/smali/classes/com/android/keyguard/KeyguardPinViewController.smali) 将其 Back 控件绑定到 `cancel_button`，输入为空时显示它并隐藏 Delete，输入非空时反转。旧版使用 `back_button` 的契约继续保留。这份公开实现来自另一机型，不能代替目标 ROM 的实测证据。

布局模型与单次序列回归覆盖两个准确标识的正常空态、已有输入、控件缺失或不可用、重复或混合标识歧义、未知标识，以及系统在输入中途清空后停止余下数字。正式适配器仍从已核验系统窗口中查询同 owner 节点，两条输入路径使用同一策略；测试不伪造系统应用归属，也不删除空输入证明。AOSP 的显式 Enter 键盘不能充当这些 MIUI 标识的真机兼容证明。实体新版本结果须单独记录。

需要重新采集时，在专用、未配对的模拟器上单独执行：

```sh
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'io.github.hsd221.phonebridge.FrontendInteractionTest#captureUnpairedScreensForVisualReview' \
  -e permissionUiTest true -e captureUi true \
  io.github.hsd221.phonebridge.test/androidx.test.runner.AndroidJUnitRunner
```

应用及弹窗始终保留 `FLAG_SECURE`。采集用例直接绘制本应用的原生 View 树，仅用于布局检查，不是系统截图能力的验证；系统截图能力由 MCP 闭环单独覆盖。测试不接入个人配对身份，不在个人手机执行。

## 十三、工具调用状态与标准实时胶囊

构建使用 compileSdk 36，保留 targetSdk 35 与 Android 11 最低版本。胶囊是默认关闭的 Android 标准 Live Updates 请求，不能保证厂商系统一定展示相同外观，也不能单独移除通知栏中的同一条调用通知。

- `ToolCallStatusTest` 覆盖并发、排队取消、重复与迟到完成、断线清空及新会话，以及屏幕分区、近期摘要、连续读屏和结果未知的处理。
- `ToolCallNotificationTest` 覆盖默认关闭及持久化、真实 NotificationManager 的调用开始与结束、并发数量、结束后保留和续接、动作与区域、敏感内容排除、清理、运行时门控、设置返回刷新和系统 Intent。
- `NotificationSystemUiTest` 在专用模拟器上运行真实前台服务，通过系统界面关闭连接类别，确认服务继续运行、调用类别仍能显示通知，最后一次调用结束 5 秒后通知列表恢复为空。它还检查关闭调用类别会禁用胶囊，并在退出时恢复测试设置。保活仅使用测试中生成的回环地址与虚构身份，不接入个人设备或实际配对服务。
- `NotificationPermissionTest` 在启动插桩前撤销通知权限，核对胶囊开关不可用且不勾选。撤销在外部完成，避免运行中的测试进程被系统终止而掩盖结果。

上述插桩已加入 `npm run test:android -- emulator-5554`。现有中文 UI 用例在重置沙箱后显式设为 `zh-CN`，不依赖镜像的默认语言。CI 保留 API 35 的完整闭环，并增加 API 36、36.1 的常规闭环；早期 API 36 镜像未开放实时更新时，应验证禁用和普通通知降级，不能将仅请求成功等同于系统已展示胶囊。实体手机和厂商 ROM 的最终外观仍需单独验收。

## 十四、部署分发与扫码配对验证

2026-11-12 本地验证通过：Bridge 类型检查与 18 项测试、Android 64 项 JVM 测试、Debug/Release Lint 与 APK 构建、Linux x64 单文件隔离冒烟、Docker 隔离冒烟、Compose 启动及健康检查，以及两份 GitHub Actions 工作流的 actionlint 检查。

API 35 专用模拟器通过既有手动配对与旋转恢复回归，以及新增二维码确认、过期、HTTP 独立授权、相机后台释放、返回与重建后重新打开、取消和系统相机授权拒绝用例。`PairingQrUiTest` 的表单与 Camera2 生命周期用例已加入常规模拟器脚本；拒绝授权和图像输入用例使用独立参数，避免更改正在运行的插桩进程权限。

光学专项使用 Android Emulator 37.2.12 的 `-camera-back imagefile:<绝对路径>`，验证了终端 ANSI 半块字符重建 PNG → Camera2/YUV → ZXing → 地址确认 → 填入表单的完整路径。生成合成输入的命令为：

```sh
npx tsx scripts/generate-qr-camera-fixture.ts /tmp/phone-bridge-qr-camera.png
```

脚本仅编码固定虚构服务地址和配对码，有效期一小时，不读取实际 Bridge 配置或访问服务。默认位置适配本轮模拟器的图像旋转与裁切；其他镜头布局可用 `--center-x`、`--center-y` 和 `--scale` 调整，需确保完整二维码及留白进入画面。把该 PNG 作为专用模拟器的后置相机输入，安装 Debug 及测试 APK 后运行：

```sh
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'io.github.hsd221.phonebridge.PairingQrUiTest#cameraImageQrReturnsToTheSameConfirmationFlow' \
  -e pairingQrUiTest true -e pairingQrImageTest true \
  io.github.hsd221.phonebridge.test/androidx.test.runner.AndroidJUnitRunner
```

此专项验证使用模拟器合成画面，尚未验证实体手机镜头与厂商 ROM。Windows x64、Linux arm64 和远端 CI 尚未在本轮执行。候选未签名 Release APK 为 7,221,076 字节，相对先前已发布的签名 APK 增加约 0.45 MiB；签名方式不同会产生少量体积差异，手机安装后占用未单独测量。

## 十五、后台剪贴板与有界媒体读取

在专用 API 35 x86_64 模拟器上执行：

```sh
npm run test:android:data -- emulator-5554
```

脚本只接受显式 `emulator-*`，会清空测试应用数据、创建临时 Bridge 身份，并写入合成媒体与剪贴板。它核验固定版本 Shizuku APK 的 SHA-256，启动真实 shell UID 2000 服务，拒绝接管已有 Shizuku；结束时只停止本次创建的服务。可通过 `PHONE_BRIDGE_SHIZUKU_APK` 使用相同校验值的本地 APK 缓存。测试 Activity 和 provider 仅编入测试 APK。

- `ClipboardTest` 在前台原生读取与外部测试应用处于前台时的 Shizuku 读取之间切换，检查文本与标签上限、非文本 URI 不被解引用、空值及后台拒绝都明确报错、读取后取消、锁屏拒绝、两级暂停与服务断开后的原生回退。
- `MediaReadTest` 将合成 PNG、HEIC 与 MP4 通过真实 MediaStore 和 MCP 回传，逐字节核对图像或资源内容，检查恰好等于大小上限、超限拒绝、独立授权和升级迁移、对应图片/视频权限、两级暂停、条目缺失与任意 provider URI 拒绝。
- `MediaContentTest` 与 Bridge 测试覆盖规范 URI、64 位 ID、MIME 集合约束、未知长度流只读到上限加一、逐块及流结束后的取消，以及 MCP 元数据不重复 Base64。MIME 错配和未知长度的边界使用纯函数测试，不以伪造系统 provider 代替 MediaStore 验证。

2026-11-12，`0.3.1-pre.1 / versionCode 14` 的同证书非调试 Release 候选在专用 API 35 模拟器通过上述两项真实数据专项；Bridge 类型检查、构建与 23 项测试，Android 71 项 JVM 测试、双构建 Lint 及 Debug/Test/Release/demo 构建也通过。Lint 两种构建均为 0 个错误，仍各有 46 个警告和 1 项提示。

模拟器结果不能替代厂商真机验证；不同 ROM 的剪贴板 Binder 契约和后台策略可能不同，未知契约会保守失败并返回不可用。
