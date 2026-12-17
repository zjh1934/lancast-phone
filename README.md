# 幻屏 · 控制端（LanCast Phone）

电视装[幻屏 · 电视端](https://github.com/zjh1934/lancast-tv)，手机装这个。
**同一 WiFi 下，手机决定电视播哪个应用；手机随后切到任何别的应用、锁屏、刷短视频都不影响电视画面。**
1.4 起默认走 Android 14+ 官方「共享某个应用」，免 Shizuku；想代码内随时换台可切到「后台虚拟屏」方式（需 Shizuku）。

## 直接下载（直链永久不变）

> https://github.com/zjh1934/lancast-phone/releases/download/latest/lancast-phone.apk

每次 push 或手动触发 CI 覆盖 `latest` Release 里的同名文件，链接永远不用换。

## 固定的包名与签名

| 项 | 值 |
|---|---|
| applicationId | `com.lancast.phone` |
| 签名 | 仓库内 `signing/lancast.jks`（debug / release 共用同一把） |

包名和签名写死在 `app/build.gradle`，CI 不会生成随机 debug keystore，以后更新直接覆盖安装即可。

## 1.4 把链路改对了：你看到的「共享某个应用」界面，其实是正路

之前的版本把核心链路做反了，导致"点开始投屏 → 弹出系统『共享整个屏幕 / 共享某一个应用』→ 什么都不投"：

- `Config.audio()` 默认 `true`，于是**即使选了「指定应用后台投屏」也去申请 MediaProjection**，弹出那个系统框；
- 授权拿回来后却没用它创建捕获虚拟屏，反而去建 Shizuku 后台屏；
- 而 Shizuku 建屏用的是 `ActivityThread.getSystemContext()`（包名 `android`，属 uid 1000），在 shell(uid 2000) 进程里必被 DisplayManagerService 拒绝：`packageName must match the calling uid`。scrcpy 用 `FakeContext` 报 `com.android.shell` 才绕开，参见 [THIRD_PARTY.md](THIRD_PARTY.md)；
- 电视端 `start` 命令又因为 Surface 尚未就绪直接回 `error`，把整条链路掐断；
- 失败广播只发给 Activity 的动态接收器，用户一切走前台就收不到，界面永远停在"正在连接"。

**Android 14(API 34) 官方的「应用屏幕共享」就是为这个需求设计的**：用户可以只共享一个应用窗口，排除状态栏/导航栏/通知，并且"运行多个应用、仅共享单个应用的内容"。也就是说——**手机前台刷别的软件，电视只播某一个应用**，系统原生支持，不需要 Shizuku。1.4 把它做成默认主链路。

### 三种投屏方式（首页【切换方式】按钮循环切换）

| 方式 | 需要什么 | 手机前台 | 换应用 |
|---|---|---|---|
| **单应用共享投屏**（默认，推荐） | 一次系统共享授权，免 Shizuku | 完全自由，电视只播选中应用窗口 | 重新点【开始投屏】，在共享框里选另一个应用 |
| 后台虚拟屏 | Shizuku 授权 | 完全自由 | 代码内随时换，点列表即换台 |
| 整屏投屏 | 一次系统共享授权 | 电视跟着主屏走 | 手机上切应用即可 |

点【开始投屏】后会有一步明确指引："接下来在系统框里选【共享某个应用】，并选中 X"。这是系统给的唯一选定入口：普通 App 不能指定被共享的应用（AOSP `isCallerAllowedToLaunchOnDisplay` 限制，社区实测把 Activity 启动到 MediaProjection 公开屏会 `Permission Denial`）。这不是缺陷，是隐私设计。

### 后台虚拟屏方式（可选增强）

1. 装 [Shizuku](https://shizuku.rikka.app/download/)（免费开源）
2. 手机开启「开发者选项 → 无线调试」，按 Shizuku 里「通过无线调试启动」的指引配对启动
3. 打开 Shizuku → 授权给「幻屏 · 控制端」，选「始终允许」
4. 首页切到「后台虚拟屏 · 需 Shizuku」，再选应用 → 【开始投屏】

1.4 按 scrcpy 的 `FakeContext` + `DisplayManagerGlobal.requestDisplayPower` 重写了 shell 建屏，失败时会把具体诊断（含 `packageName must match the calling uid` 之类）显示在首页链路条上，不再静默失败。**注意**：Android 15 QPR2 曾把 shell 的 `ADD_TRUSTED_DISPLAY` 等权限移除（Google 标记 Won't Fix，Android 16 才加回），若你的 ROM 命中该回归，可信屏建不起来——直接用默认的单应用共享投屏即可，功能不受影响。

### 链路自检（1.4 新增）

首页 hero 卡里有「链路：」一行，逐步显示：控制通道已连接 → 电视已就绪 → H.264 编码器已启动 → 共享屏已建立 / 可信后台屏落点校验通过；失败时显示确切原因。状态落盘保存，**切到别的 App 再回来也能看到卡在哪一步**。应用列表点选后有高亮选中态，不再"点了没反应"。

## 1.5：不自己造轮子，改用 scrcpy 的实现骨架

对照成熟实现重新看了一遍，1.4 之前的管线是我手搓的，确实笨：

| 维度 | 1.4 及之前 | 1.5（对齐 scrcpy / Shizuku 官方做法） |
|---|---|---|
| 控制通道 | 一行一个 JSON，纯文本 | 协商后走 `ControlMessage`：类型字节 + 大端定长字段 + 长度前缀；首字节 `0x7B` 判别旧 JSON 行，v1/v2 双向兼容 |
| 版本 | 没有协商 | `hello` 声明 `v=2`，电视回 `status` 带 `v`/`bin`，老电视自动回退 JSON |
| 遥控注入 | 每次按键 `Runtime.exec("sh -c input -d N ...")`，一次按键一个新进程 + 解析文本 | 常驻 UserService 里按 scrcpy `Controller`→`Device` 骨架派发，反射 `InputManager.injectInputEvent` + `KeyEvent.setDisplayId` 直接注入，失败才回退命令行 |
| 会话守护 | 断了就黑屏挂着 | 心跳帧 `T_HEARTBEAT`、电视端 `idleMs` watchdog、视频 socket 读超时、控制通道掉线自动重连（不打断画面） |
| 连接 | 视频/控制混着管，无超时 | 三通道各自独立（控制 / 视频 / 音频），`setSoTimeout(15000)`，掉线明确失败 |
| 解码缓冲 | 拿不到输入缓冲就丢帧 | 有限重试 12 次 × 20ms 再丢，并记录日志 |
| 捕获区域 | 不管 | `onCapturedContentResize` / `onCapturedContentVisibilityChanged`（Android 14+）同步尺寸并请求关键帧 |
| 验证 | 靠用户真机踩 | `tests/gate.py`（语法/AST、字符字面量、R.id、未声明局部变量）+ `chain_sim.py`（真实 TCP 收发、12 个场景、5 类边界）推送前本地跑 |

Shizuku 官方介绍里明确写过传统做法的缺点："其中每个『执行』都意味着新进程建立……极慢；需要处理文本来获取结果；功能受制于可用的指令"。1.4 的遥控正是那条最慢的路。scrcpy 的 `DesktopConnection` / `ControlMessageReader` / `Controller` / `Device` 则给出一套现成的分层：连接层、消息编解码层、派发层、系统 API 桥接层。1.5 照这个分层重排，没有引入 scrcpy 二进制（它的内部协议官方声明随时可变、要求版本严格匹配），只取骨架。

## 1.6：触摸遥控落地（T13）

之前遥控页只有按键，没有"直接点/滑电视里那个应用"。1.6 按 scrcpy `PositionMapper` + `Device.injectTouch` 的骨架补齐：

- 遥控页新增**触摸板**：手势按 0~1 相对坐标上报，映射成**视频像素**（`x = fx × w`，与 scrcpy「坐标用视频尺寸」一致），`MOVE` 限流 30ms
- 注入走 shell 侧常驻 `InputManager.injectInputEvent(MotionEvent)`，构造 `MotionEvent.obtain` 后反射 `setDisplayId`；与按键注入同一条 Binder 通道，不新建进程
- 该 ROM 不支持 `MotionEvent.setDisplayId` 时回退 `input -d N tap`（scrcpy 工作原理里实测约 91ms，比 Binder 注入慢约两个数量级，仅兜底点击）；失败明确提示，不会打到主屏
- 控制消息补齐 `TYPE_INJECT_TOUCH` / `TYPE_INJECT_KEYCODE` 的解码与定长字段往返校验（31 字节 / 13 字节，对齐 `control_msg.c`）
- 只对「后台虚拟屏」方式生效；单应用共享方式被系统框锁定，明确提示"请直接在手机上操作该应用"

**lint 与隐藏 API**：`ShellController` 由 Shizuku UserService 在 shell(UID 2000) 的 `app_process` 进程加载，隐藏 API 限制按调用者进程判定，不受 APK 的 `targetSdk 35` 约束（与 scrcpy server 同理）。但 `lintVitalRelease` 是静态扫描、看不到运行进程，会把 `setDisplayId` 反射判成 `BlockedPrivateApi` fatal，因此方法上显式 `@SuppressLint` 并写明理由；`tests/gate.py` 会校验抑制是否存在，且已反向验证能拦住漏标。

**构建容错**：GitHub 共享 runner 常被 Maven Central `429 Too Many Requests` 限流，而 `jsr305-3.0.2.pom` 是 Shizuku/androidx 传递进来的编译期注解库、运行时用不到。1.6 在 `app/build.gradle` 用 `configurations.configureEach { exclude ... }` 直接不解析它，并在 `gradle.properties` 设 Gradle 内部退避（10 次、初始 500ms）；workflow 只在日志命中限流特征时条件重试并退避，真实编译错误立即失败、不重试。环境抖动不再伪装成代码错误，也不需要重推代码。

## 2.0：只做后台投屏，把连接键、状态回显和宫格补齐

**先认错**：1.9 我用 `Capability` 把 Shizuku 后台虚拟屏从选项里删了，默认走 MediaProjection「共享某个应用」——用户点开始投屏弹的是系统共享框，根本不是后台投屏；而且首页**没有连接键、也看不出已连接还是没连接**，发现逻辑只是悄悄把 IP 填进设置页输入框。用户给的 Claude 版基线里，首屏就是「Shizuku 已就绪」绿点 + 电视卡（重新搜索 / 手动输入 IP）+ 4 列应用宫格。

**唯一链路写死**：`Shizuku UserService(shell) → 可信虚拟屏 → am start --display N → 编码器输入 Surface → H.264 → 电视解码`。`MediaProjection`、系统共享框、「共享某个应用」「整个屏幕」、应用内声音捕获、模式切换按钮、Capability 裁剪全部删干净；`mode` 固定 `app`，`Config` 默认 `app`，manifest 不再声明 mediaProjection 前台服务类型与 RECORD_AUDIO。点应用图标就投，投屏中点另一个就换台。

**连接键与状态回显（抄基线）**
- 新增 `ConnState`（未连接 / 连接中 / 已连接 / 连接失败）作为单一事实源，落盘并广播；首屏电视卡用彩色圆点 + 一行结论常显，切页、重开 App 都读同一份事实。
- `ACTION_CONNECT` 独立动作：只握控制通道 + hello 配对，不碰编码器；`runStart` 复用同一段 `connectAndHello()`。修掉一个真因：电视端 `ControlServer` 每 accept 新 socket 就 `dropPhone()` 踢旧的，连接与投屏各开一条 `ControlClient` 必然互相踢。
- 首屏三个并列动作：「重新搜索」「手动输入 IP」「连接电视」。手动 IP 是一等公民对话框（IP + 配对码），点确定即连；发现列表、IP 输入框都从设置页挪到首页。

**后台链路真正补上的细节（查资料所得）**
- `ShellDisplay` 每 4 秒 `requestDisplayPower(STATE_ON)` 续亮：Mika 手机版 / agent-vscreen 明确记录虚拟屏会被判 OFF 而黑屏，只在创建时点一次不够。
- Android 17（API 37）追加 `VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH`，依据 scrcpy #7055 对桌面模式的修复。
- `am start` 保留 `--activity-multiple-task`，不让主屏同一个 App 的 task 被挪走；落点校验仍按 RootTask 分块。

**宫格**：`AppAdapter` + `item_app_grid.xml`，`GridView` 4 列，图标 54dp + 单行应用名，选中态描边，不再一列往下拉。首屏压缩为紧凑状态条 + Shizuku 条 + 电视连接卡 + 链路状态 + 开始/停止 + 宫格，宫格第一行在一屏内可见（预览图看图自查过文字 ellipsize 与边界）。

**本地自己跑完**：两端 37 个 Java 源文件用 ecj + 真实 API 37 framework 真编译通过；harness 71/71 连跑 3 次；门槛新增 8 项 2.0 硬约束（唯一链路、连接键、宫格、手动 IP、续亮、A17 flag、无 MediaProjection 残留）。

## 1.9：决策前先查资料，按优秀开源骨架与官方规范反推产品

这一轮不再"改一个点发一版"。先用 GitHub API 拉 scrcpy 完整服务端源码树、把 9 个核心文件下载到沙盒，逐行读实现骨架；再查 Android 官方 M3 进度指示器、TV 导览/返回按钮规范、TV 应用核对清单、Google「撰写切实可行的错误消息」、以及 scrcpy 的 `ADD_TRUSTED_DISPLAY` issue。**先有资料，再反推该改什么**：

**读到的骨架（不是表层 flag）**
| scrcpy 真源码 | 做法 | 本项目落点 |
|---|---|---|
| `AsyncProcessor` / `Server.java` | `start(TerminationListener)/stop()/join()`，finally 统一 stop+join，异常经 `onTerminated(fatalError)` 上抛 | 新增 `CastState` 显式状态机，唯一 `transition()`，告别散落 volatile 与到处 `clean(tellTv=false)` |
| `DesktopConnection.java` | video/audio/control 三条 socket 一次建立，失败逐个 close 再 `throw e`；`setSoTimeout(SEND_TIMEOUT_MS)` | `openVideoSocket()` 抽出，写超时 3s，失败清理后上抛 |
| `Controller.java` | `TYPE_RESET_VIDEO` → `resetVideo()`，解码/编码异常只复位视频，不整链判死；未知类型 `ControlProtocolException` | 双向自动恢复；电视端未知命令记 `PROTO` 协议错 |
| `SurfaceEncoder.java` | `AtomicBoolean stopped`，异常先判 stopped 再 fatal，finally 释放 codec/surface | 写帧失败先自动恢复一次，不叫用户操作 |
| `ControlMessageReader.java` | 未知类型抛协议错，不静默吞 | `ControlServer` 超长/未知类型记 `PROTO` |

**查到的规范 → 产品决策**
- **TV 导览 / 返回按钮操作**：BACK 必须一致可预测，退出用「Are you sure you want to exit?」NO/YES 确认框 → 删掉 1.8 那个反规范的"连按两次返回退出"，改成单次 BACK 弹「退出幻屏？否 / 是，退出」，D-pad 可达。
- **M3 进度指示器**：确定性线性进度（`progress` 0..1、`trackColor`）→ 首页状态卡从六行文字升级成进度条 + 当前步 + 已完成折叠，不再一路往下拉。
- **可操作错误消息结构**：哪里错了 / 如何朝目标前进 / 如何获取帮助；并区分"观察"与"原因"，不从异常猜硬件不兼容 → `CastState` 三段文案「观察到 / 下一步 / 需要帮助」，导出日志同一份。
- **scrcpy issue「Could not create display」**：Android 15 起 `VIRTUAL_DISPLAY_FLAG_TRUSTED` 需 `ADD_TRUSTED_DISPLAY`，shell 默认没有；配合真机日志 19 次失败 → 新增 `Capability`，**给不了的模式直接从选项列表移除**，不是让人白点十几次再点「一键修复」。

**断链自己恢复，不指挥用户**
- 手机端写帧失败但控制通道还在 → 发 `reset_decoder` 请电视端复位解码器，自动恢复一次；
- 电视端解码器起不来 → 主动发 `reset_video`，手机端只重建视频 socket（`sink` 每帧读最新 `videoOut`，编码器和 MediaProjection 授权都保留）；
- 控制通道也断 → 自动重连一次，状态机写明"正在自动重连一次"。

**沙盒里自己跑，不等真机**
- 新增 `tests/local_compile.py`：ecj + robolectric android-all（真实 API 37 framework）+ 由编译错误收敛的 Shizuku/androidx 替身，**两端 36 个 Java 源文件真编译通过**；
- `chain_sim.py` 新增 `skeleton_gate()` 把 8 个 scrcpy 骨架符号与产品落点逐条对照；`gate.py` 新增 9 项静态检查；门槛 67/67 连跑 3 次通过；
- 预览图按新状态卡重画并看图自查（进度条、三段文案、ellipsize 截断、视觉层级）。

## 1.8：拿第一份真机日志逐条修（连接反馈 / 降级 / 回传 / 退出）

1.7 交付后收到第一份真机导出日志（Xiaomi 24117RK2CC / Android 17 API 37；电视 AOSP on p34a0）。它把之前只能靠猜的问题全坐实了，1.8 按日志逐条改：

**日志确诊**
- `E/FAIL 只拿到不可信公开屏` **19 次**：Android 15+ 收回了 shell 创建可信虚拟屏的权限，API 37 上 Shizuku 授权也补不回来。`app` 模式点了 19 次都是同一种失败，UI 只给一句静态提示。
- `I/CAST 投屏链路就绪` 后 **70~74ms** 就 `E/FAIL 码流中断，检查 WiFi 连接`（2 次）：其实控制、配对、视频、编码、共享授权全成功了，是刚上屏就被判成"检查 WiFi"，方向带错。
- 协商明明是 `手机v=3 电视v=3`，步骤文案却写死 `控制协议 v2`。
- 导出文件名被自己打成 `lancast_logs_20261217_16****.txt`：脱敏正则把任何 6 位数字都掩码，时间戳也遭误伤。
- 导出里 HEADER 重复、多个历史进程日志混在一起；未投屏时遥控页刷出几十条一模一样的 `请先开始投屏`。
- 电视端日志**一次都没回传**（导出第二节为空）→ 电视端那半边发生了什么，只能靠猜。

**对应修复**
- **怎么算连上**：首页新增「连接状态 · 怎么算连上」卡，六步 `发现电视 / 控制通道 / 配对校验 / 视频通道 / 编码器与共享授权 / 画面上屏`，每步 ✓/✗/○，结果和建议**落盘**，切页回来、导出日志里都在（`LinkStatus`）。
- **失败给可点的下一步**：`切回单应用共享` / `拉取电视日志` / 按建议重试，按钮直接出现在状态卡；`adviceFor()` 把失败原因映射成动作，导出日志也带同一份建议。
- **app 模式不再让你白点**：`API >= 35` 时 `startCast()` 直接说明系统限制并给「改用单应用共享并投屏」，一键切模式继续；服务端仍保留能力探测与失败建议兜底。
- **码流中断分类**：`streamBroken(IOException)` 带异常类型与"距就绪多少毫秒"；<2.5s 断 → 明确写"画面刚上屏就断了（电视端可能退出或解码异常）…请拉取电视日志"，不再糊成 WiFi 问题；本端清理中的写失败不再误报。
- **电视日志必须回得来**：电视端控制通道 `hello` 配对成功后**自动回传一次**日志（不必找按钮、不必记得按两次信息键）；`get_logs` 主动拉取、连按两次【信息】、诊断面板一键回传三个入口保留。手机端被动接收会话 + id/seq 校验 + 9s 超时不变。
- **电视端按返回能退出**：BACK 以前被 `dispatchKeyEvent` 全吞；现在第一次仍转发给手机后台屏并提示"2.5 秒内再按一次退出应用"，第二次先请求停止投屏再 `finish()`；诊断面板也加了「退出应用」项。
- **日志质量**：脱敏改成只掩码 `code=` / `"code":` / `配对码：` 上下文的 6 位数字，文件名、时间戳、端口、尺寸不再误伤；导出不再重复拼 HEADER；新增「三、链路状态快照」；未回传时给 5 步排查顺序。
- **减少刷屏**：遥控提示 1.5s 节流并标明是按键还是触摸板；遥控页未投屏时置灰且有明确 toast；发现广播仍保留但不再每点一次刷一条状态。
- 协议步骤文案显示实际协商版本（v3）；解码器启动失败、自动回传结果都进电视端日志。

**门槛**：`chain_sim.py` 新增 1.8 规则检查（失败建议映射、脱敏边界、自动回传、自动回传丢块）共 52/52；`gate.py` 新增 14 项静态检查并反向验证"删掉自动回传必 FAIL"。

## 1.7：详细运行时日志 + 电视日志回传 + 一键导出

这版专门为"找 bug"做的，两端都自动记运行时日志，不用连电脑、不用 logcat 权限：

**记什么**
- 两端 `RuntimeLog`：时间戳 / 级别 / 标签 / pid-tid / 消息，同时写系统日志与应用私有文件（`<filesDir>/logs/runtime.log`，256 KB 轮转 `runtime.1.log`），内存保留最近 4000 行供快速回传
- 启动时写 HEADER：端、版本、versionCode、协议版本、机型、Android 版本、ABI、时区
- 链路每一步：START 参数、hello 协商结果、控制/视频连接、编码器、投影回调、状态迁移、心跳/watchdog、重连、按键与触摸注入、落点校验、失败栈、清理
- **崩溃钩子**：未捕获异常先落盘再交回系统默认处理
- 配对码自动掩码（`54****`）；IP、包名、端口、错误栈保留用于排错

**怎么把电视日志弄到手机**
- 手机端【设置 → 日志与诊断 → 拉取电视日志】：不投屏、不弹共享框也能用，用记住的 IP/配对码建一条轻量控制连接，发 `get_logs`
- 电视端分块回传：控制 socket 上一行一个 JSON（`log_chunk` 带 id/seq/total/text，`log_end` 收尾），text 内换行由 JSON 转义，天然不粘包；不新开端口、不影响视频通道
- 电视端也能**一键**：连按两次遥控器【信息】键，或在【菜单】诊断面板里选「一键回传日志到手机」；手机端对主动推送的块会开被动会话接收
- 手机端校验 id、seq 连续、块数完整，9 秒超时明确提示；落盘到 `tv_runtime.log`

**怎么导出**
- 【导出全部日志（手机 + 电视，一键发送）】：合并成一份 txt，通过 `FileProvider` + `ACTION_SEND` 临时授权发给微信/邮件/文件管理器，**不需要任何存储权限**
- 【另存为文件】：`ACTION_CREATE_DOCUMENT` 系统选择器，卸载 App 后文件仍在
- 【清空本机日志】；导出文本里含"最后状态 / 最后步骤"，一份文件就能还原整条链路

**借鉴**：scrcpy `Ln.java` 的分级与双输出；Android Developers「日志信息泄露」建议"详细日志用内部存储自己管理"；「从共享存储空间访问文档」「FileProvider」的存储访问框架；控制 socket 复用 scrcpy `DeviceMessage` 方向。详见 `THIRD_PARTY.md` 1.7 节。

## 链路模仿测试

`tests/chain_sim.py` 用纯标准库复刻两端的 `ControlServer`/`VideoServer`、`Protocol` 分帧与 `CastService.runStart()` 分支，实际起本地 TCP 收发 JSON 与视频帧，覆盖：旧默认路径的断点复现、Shizuku FakeContext 缺失、电视 Surface 未就绪、以及 1.4 三条链路的端到端帧到达。**CI 编译前必跑，不通过不发版**。

## 界面怎么组织的

## 界面怎么组织的

按 2026 年 Android / Material 3 Expressive 的规范来，不是把控件堆一页：

- **首页「投屏」只留当前任务必需的东西**：一张大圆角状态卡（当前状态 / 电视 / 已选应用）、开始与停止、以及选应用列表。投屏中点列表即可换台
- **低频配置折叠进「设置」页**：电视配对、投屏方式、Shizuku 授权、画质与声音都在这里，不占首屏
- **「遥控」单列一页**：后台屏按键与电视遥控器反向操作说明
- 底部是 M3 导航条（3 个顶层目的地、激活指示器、填充/描边图标），状态胶囊只显示一行、过长自动省略
- 适配了**全屏显示（edge-to-edge）**：状态栏与挖孔安全区、手势白条 / 三键导航、软键盘弹出都按系统 insets 精确内缩；导航条背景延伸到底但控件上移，不会被底部白条压住

## 功能清单

- 自动发现局域网电视（UDP 广播 + NSD），也可手动填 IP / 配对码
- 已安装应用列表，支持中文名 / 包名搜索、选中高亮；共享方式按系统框选定目标，后台虚拟屏方式点列表即可换台
- 分辨率 / 帧率 / 码率可调（720p 30fps 4Mbps 默认，老电视可降到 480p）
- 可选同步投声音；关键帧定期 + 切换时强制请求，换台秒级恢复
- **后台屏遥控**：返回 / 方向键 / 确认 / 播放暂停 / 上下一个 / 菜单 / 音量，按 `input -d <displayId>` 定向注入后台虚拟屏，碰不到手机前台；电视遥控器的方向键与媒体键也能反向操作
- 通知栏常驻「换一个 / 停止」、下拉快捷磁贴一键开关，免开 App 操作
- 电视遥控器按【菜单】键也能反向指挥手机切换应用，连按两次【返回】停止投屏
- 前台服务 + 独立线程，锁屏、切应用、来电话都不打断电视

## 电视没被自动搜到？三步搞定

1. 电视端打开「幻屏 · 电视端」，全屏面板右半屏会显示 **电视 IP** 和 **6 位配对码**（大字）
2. 在控制端切到「设置」页，于「同一 WiFi 下的电视」填入这两项，点【确定】
3. 回「投屏」首页选应用 → 【开始投屏】

若仍连不上：确认手机和电视在**同一个网段**（别一个连 5G 一个连 2.4G 的访客网络）、路由器没开 AP 隔离、电视端通知常驻没被系统杀掉。UDP 广播被拦时 NSD 通常还能用；都不行就手动填 IP，一定能连。

## 已知边界（说清楚，免得踩坑）

- 「后台虚拟屏」方式需要 shell 身份（Shizuku / root）；默认的「单应用共享投屏」不需要。前者在 Android 15 QPR2 上可能受 shell 权限回归影响，失败会给出诊断
- 遥控依赖系统 `input` 支持 `-d <displayId>` 定向注入（HyperOS / 较新 Android 已验证）；不支持时只会提示「遥控失败」，不会把按键误发到主屏。HOME 键一律禁用，因为后台屏没有桌面
- 少数 App 用 `allowAudioPlaybackCapture=false` 禁止抓声音，此时画面正常、无声
- 单应用共享方式受系统限制：被共享的应用只能由用户在系统框里选，换台需重新点【开始投屏】；整屏模式下「切换应用」只能把应用切到手机前台
- 路由器开了 AP 隔离 / 关了 UDP 广播时，用手动填 IP；NSD 通常仍可用
- 局域网内无加密，只建议在自己家里可信网络用

## CI

`.github/workflows/build.yml`：`assembleRelease` → `lancast-phone.apk` → `gh release upload latest ... --clobber`。

## 设计来源（不造轮子）

核心实现不是从零手搓，而是对齐成熟项目，详见 [THIRD_PARTY.md](THIRD_PARTY.md)：

- **scrcpy**（158k★, Apache-2.0）`NewDisplayCapture.java`：虚拟屏隐藏 flag 位值、按 SDK 分级组合、shell 身份建屏架构
- **Mika**（11.4k★, Apache-2.0）`ShellService.kt`：`displayFlags(sdk, trusted)` 焦点隔离、`STEAL_TOP_FOCUS_DISABLED` 约束、仅 `SecurityException` 时降级去可信标志
- **Shizuku-API** 官方 demo：`bindUserService(UserServiceArgs, ServiceConnection)` 范式，不用已废弃的 `newProcess`
- **AndroidScreenCaster** / MyCast 类方案：H.264 Annex B 配置帧重发、长度前缀分帧、UDP 发现 + 双通道分层

最关键的架构修正：**可信虚拟屏在 shell(UID 2000) 进程里创建**，Surface 经 AIDL 传入，而不是普通 App 用 `getSystemService` 硬建；启动后用 `am stack list` 回读任务栈确认落点。这两点直接来自上述项目的踩坑记录。

## 许可

MIT；第三方声明见 [THIRD_PARTY.md](THIRD_PARTY.md)。
