# 第三方代码与设计来源

本项目不重复造轮子，核心实现直接对齐以下成熟开源项目。按各自许可证保留声明。

| 项目 | 许可证 | 借鉴位置 | 用于本项目的哪部分 |
|---|---|---|---|
| [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) (158k★) | Apache-2.0 | `server/.../video/NewDisplayCapture.java`、`device/Device.java`、`wrappers/DisplayManager.java`、`wrappers/ServiceManager.java` | 虚拟屏隐藏 flag 位值与 SDK 分级、`Device.startApp()` 的 `FLAG_ACTIVITY_NEW_TASK` + `ActivityOptions.setLaunchDisplayId`、shell 服务端架构、码流与控制通道分离 |
| [wangzan101/Mika](https://github.com/wangzan101/Mika) (11.4k★) | Apache-2.0 | `app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt` | `displayFlags(sdk, trusted)` 焦点隔离组合、`STEAL_TOP_FOCUS_DISABLED` 需与 `OWN_FOCUS`+`TRUSTED` 同用、`retryWithoutTrust` 仅 SecurityException 降级、反射构造 DisplayManager 而不是 `getSystemService` |
| [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) | MIT | `demo`、`api` 模块 | `Shizuku.bindUserService(UserServiceArgs, ServiceConnection)` 官方范式、AIDL `destroy()`、`ShizukuProvider` 声明；不使用已废弃的 `Shizuku.newProcess` |
| [magicsih/AndroidScreenCaster](https://github.com/magicsih/AndroidScreenCaster) | MIT | 发送端编码与 TCP 分帧 | H.264 Annex B 配置帧（SPS/PPS）重发、长度前缀 TCP 分帧、仅视频最小链路 |
| [MyCast](https://github.com) 类局域网投屏方案 | - | sender/receiver/common | UDP 广播发现 + 控制/码流双通道分层 |
| AOSP `Activity launch policy` / `MediaProjection` 文档 | CC-BY | - | `ActivityOptions.setLaunchDisplayId` 与跨屏启动限制、应用屏幕共享边界 |

## 具体对齐点（对比原先手搓版本）

1. **隐藏 flag 不再靠 `getDeclaredField` 猜**：照 scrcpy `NewDisplayCapture` 直接硬编码 AOSP 内的位值（`1<<6` … `1<<17`），这些常量本就不在 public SDK 里，硬编码比反射更可靠。
2. **按 SDK 分级而非全量 OR**：Android 13 才加 `TRUSTED/OWN_DISPLAY_GROUP/ALWAYS_UNLOCKED/TOUCH_FEEDBACK_DISABLED`，Android 14 才加 `OWN_FOCUS`；`STEAL_TOP_FOCUS_DISABLED` 只在 trusted 且 14+ 时加，否则主屏焦点会被抢。
3. **降级策略照 Mika**：只有捕获到 `SecurityException`（如 shell 缺 `ADD_TRUSTED_DISPLAY`）才去掉可信标志重试，其它异常原样报错，不再挨个 flag 盲目试。
4. **建屏放到 shell 身份进程**：普通 App 建可信虚拟屏受 `ADD_TRUSTED_DISPLAY`（signature|role）限制。改为通过 Shizuku UserService 在 `app_process`/UID 2000 进程内用反射构造 `DisplayManager`（`DisplayManager(Context)` 隐藏构造器），Surface 经 AIDL 传入；失败才回退 App 进程公开屏。
5. **不再用已废弃的 `Shizuku.newProcess` 反射兜底**：单一 UserService 通道，失败明确报错。
6. **启动落点回读校验**：照虚拟副屏实践，`am start --display` 后用 `am stack list` / `dumpsys activity activities` 轮询确认目标包确实落在虚拟屏，而不是只靠 shell 输出里有没有 "error" 猜。
7. **配置帧重发**：关键帧前重发 SPS/PPS，对齐 Annex B 实践，换台/重连后解码器能立刻起画。
8. **启动强制新建 task**：照 scrcpy `Device.startApp()` 的 `FLAG_ACTIVITY_NEW_TASK` + 指定 display，再加 `FLAG_ACTIVITY_MULTIPLE_TASK`。若用户恰好在主屏使用同一个 App，系统可能把主屏 task 挪到虚拟屏，直接破坏「手机照常用」——这是 Mika 明确记录的坑。
9. **定向按键注入**：照 Mika / 虚拟副屏实践的 `input -d <displayId> keyevent <key>`，遥控只作用于后台屏；**禁发 HOME**（后台屏无桌面，HOME 会落到主屏），注入失败也不退回无 `-d` 的 `input`。
10. **落点回读按 RootTask 分块**：`am stack list` 按 `RootTask`/`Stack id` 分块、`dumpsys activity activities` 按 `displayId=N` 分段，段首数字精确匹配，避免 `displayId=2` 误命中 `20`。

## 1.4 链路修正新增的对齐点

| 来源 | 借鉴位置 | 用于本项目 |
|---|---|---|
| scrcpy `FakeContext.java` / `wrappers/DisplayManager.java` | `PACKAGE_NAME = "com.android.shell"` 的 ContextWrapper | 重写 `ShellDisplay.displayManager()`：不再用 `ActivityThread.getSystemContext()`（包名 android），避免 `SecurityException: packageName must match the calling uid` |
| GitHub「Displays」「Agent screen 建不出来」实现笔记 | `DisplayManagerGlobal.requestDisplayPower(id, STATE_ON)` | shell 建屏后点亮第二块屏，否则 state=OFF、编码器 Surface 全黑 |
| Android Developers「媒体投影」「分享应用界面」 | Android 14 应用屏幕共享：只共享单个应用窗口、可同时运行多个应用、`onCapturedContentVisibilityChanged`/`onCapturedContentResize` 回调 | 把「共享某个应用」做成默认主链路 `share`，免 Shizuku 且手机前台不受影响 |
| Android Developers「擷取影片和音訊播放」 | `MediaProjection` 令牌可被系统撤销、`registerCallback` 的 `onStop` | 给 projection 注册回调，令牌撤销时明确失败而不是继续发黑屏 |
| AOSP `ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay` 与社区虚拟屏探针（T5/T7 实测） | 普通 App 建的屏幕一律 untrusted；即使 MediaProjection 公开屏，往上启动别的 Activity 也是 `Permission Denial` | 不假装能"代码内指定共享哪个应用"，改在系统框选定；换台明确提示重新授权 |
| Google Issue Tracker「Virtual display from shell broken in Android 15 QPR2 Beta 1」 | shell 的 `ADD_TRUSTED_DISPLAY` 等被移除（Won't Fix，Android 16 加回） | `app` 方式失败时回读诊断并提示改用 `share`，不静默失败 |
| Android 14 `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` 规则 | `getMediaProjection()` 必须在对应类型 FGS 运行期间调用 | `startFg()` 在 `runStart` 之前，且只有 share/screen 才用该类型 |

链路模仿测试 `tests/chain_sim.py` 复刻两端 `ControlServer`/`VideoServer`、`Protocol` 分帧与 `runStart` 分支，作为无真机环境下的回归验证。

## 1.5 实现骨架对齐（不再只取表层 flag）

| 来源 | 借鉴位置 | 用于本项目 |
|---|---|---|
| scrcpy `DesktopConnection.java` / `ControlChannel.java` | 视频、音频、控制三类独立 socket；控制 socket 全双工；`ControlMessageReader` + `DeviceMessageWriter` | 控制/视频/音频分层，各自超时与掉线处理 |
| scrcpy `ControlMessage.java` / `ControlMessageReader.java` / `app/src/control_msg.c` | 一字节 type + 大端定长字段 + 字符串长度前缀；未知类型即协议错 | 两端 `ControlMessage.java` 的 `[u8 type][u16 len][payload]` 帧与定长字段编解码；`toJson()` 把二进制命令转成等价 JSON 派发 |
| scrcpy `Controller.java` | 接收循环解出一条消息后按 type 派发到 `Device` 的具体方法 | 控制通道解码→`handle()` 派发；`ShellController` 作为 shell 侧派发层 |
| scrcpy `Device.java` / `Controller.injectText()` | `InputManager.injectInputEvent()` 注入 KeyEvent/MotionEvent，注入前给事件设非主屏 displayId | `ShellController.injectKey()` 反射 `KeyEvent.setDisplayId` + `InputManager.injectInputEvent` |
| scrcpy「面向开发者的文档」 | "客户端与服务端分别使用视频、音频与控制三类独立套接字通信"；"协议必须视为内部协议…客户端必须始终与匹配版本的服务端一起运行" | 不照抄 scrcpy 线协议，自定 `ControlMessage` 但做 `hello` 版本协商与 v1 回退 |
| scrcpy `PositionMapper` / `PointersState` | 坐标映射、多点状态、拒绝过期尺寸的位置事件 | `injectTouch` 预留 x/y/w/h/pressure/buttons 字段（暂未接 UI） |
| Shizuku 官方「简介」 | "每个执行都意味着新进程建立…极慢；需要处理文本来获取结果；功能受制于可用的指令" | 遥控从 `Runtime.exec` 命令行改为常驻 Binder 调用 |
| Android Developers「分享应用界面」 | `onCapturedContentResize` / `onCapturedContentVisibilityChanged` | 捕获区域变化与可见性回调 |
| Google Issue Tracker「Virtual display from shell broken in Android 15 QPR2 Beta 1」 | shell 权限回归 | `app` 方式失败读诊断并建议回退 `share` |

`tests/gate.py` / `tests/chain_sim.py` 复刻两端连接层、消息编解码层与派发层，作为无真机环境下的回归门槛（对应「先建可编译替身、再写实现」「假服务端端到端 harness」的工作方式）。

## 1.6 触摸控制对齐点

| 来源 | 借鉴点 | 本项目 |
|---|---|---|
| scrcpy「工作原理」（改协议层前必读对应文件） | 控制消息 `INJECT_TOUCH_EVENT` 32 字节定长；面板上是 0~1 相对位置，控制通道换算成**视频尺寸**、adb 兜底换算成设备像素；`adb shell input tap` 约 91ms，控制注入约 115µs~1ms | `ControlMessage.injectTouch` 31 字节定长 + `toJson` 解码；`CastService.injectTouch` 按 `w/h` 映射；Binder 优先、`input -d N tap` 仅 DOWN 兜底 |
| scrcpy `Device.java` / `InputManager` wrapper | `injectInputEvent(InputEvent, INJECT_MODE_ASYNC)`，注入前给事件设 displayId | `ShellController.injectTouch()` 反射 `MotionEvent.setDisplayId` + `InputManager.injectInputEvent` |
| scrcpy `PositionMapper` / `PointersState` | 拒绝尺寸不匹配的过期位置事件、多点状态 | 坐标先 clamp 到 0~1 再乘当前 `w/h`，`onCapturedContentResize` 更新尺寸；MOVE 限流 30ms |
| scrcpy `ControlMessageReader` / `app/src/control_msg.c` | 一字节 type + 大端定长字段、未知类型抛协议错 | 两端 `toJson` 补齐 `TYPE_INJECT_TOUCH` / `TYPE_INJECT_KEYCODE`；`chain_sim.control_message_gate()` 做字段往返与未知 type 拒绝校验 |

## 2.0 决策前查资料：后台投屏唯一链路与设备配对

| 来源 | 读到的细节 | 落点 |
|---|---|---|
| 用户给的 Claude 版基线截图 | 首屏 Shizuku 绿点 + 电视卡（重新搜索 / 手动输入 IP）+ 4 列应用宫格；电视端大字显示 IP/配对码/设备名 | `ConnState` + `ACTION_CONNECT` + 首屏连接卡 + `GridView` 4 列；电视端文案对齐 |
| Mika 手机版 [#618 / #614]、agent-vscreen | shell 身份建隐藏屏、每 4 秒续亮、`am start --display N`、`input -d N`；`OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED` 不抢主屏焦点 | `ShellDisplay.startKeepAlive()`；保留既有 flag 分级 |
| scrcpy #7055（Android 17 桌面模式） | API 37 需 `FLAG_ALLOWS_CONTENT_MODE_SWITCH`，否则 launcher/desk 不开 | `F_ALLOWS_CONTENT_MODE_SWITCH` |
| scrcpy issue #6130 / Google Issue Tracker | A15 QPR2 曾收回 shell 的 `ADD_TRUSTED_DISPLAY`，A16 起加回（Won't Fix / Intended Behavior） | **撤销 1.9 的 `Capability` 裁剪**：能跑的路不该因"可能失败"就从选项里删掉 |
| Android Developers「本地网络权限」 | A17 起局域网 UDP/TCP/NsdManager 需本地网络权限；系统选择器路径可免 | 保留「手动输入 IP」直达路径与 UDP+NSD 双发现 |
| scrcpy `ControlServer`/`DesktopConnection` 单连接归属 | 新 socket 会踢掉旧连接 | `connectAndHello()` 单一 `control`，连接与投屏复用同一条 |

## 1.9 决策前查资料：骨架与官方规范

**先查再改**：GitHub API `git/trees/master?recursive=1` 拉 scrcpy 90 个服务端文件，下载 9 个核心实现到沙盒 `_ref/scrcpy/` 逐行读（`Server.java`、`AsyncProcessor.java`、`Device.java`、`NewDisplayCapture.java`、`Controller.java`、`DesktopConnection.java`、`SurfaceEncoder.java`、`ControlMessageReader.java`、`Ln.java`）。

| 来源 | 借鉴的实现细节 | 落点 |
|---|---|---|
| scrcpy `AsyncProcessor`/`Server` | `TerminationListener.onTerminated(fatalError)`、finally 统一 stop+join | `CastState` 单一 `transition()` |
| scrcpy `DesktopConnection` | 三条 socket 分离、`SEND_TIMEOUT_MS`、失败逐个 close 再 throw | `openVideoSocket()` + `setSoTimeout` |
| scrcpy `Controller`/`SurfaceEncoder` | `TYPE_RESET_VIDEO`、`AtomicBoolean stopped`、异常不整链判死 | 双向自动恢复 |
| scrcpy `ControlMessageReader` | 未知类型 `ControlProtocolException` | 电视端 `PROTO` 分类 |
| [scrcpy issue #6130 / 虚拟屏错误报告] | A15 需 `ADD_TRUSTED_DISPLAY`，root/LineageOS 补丁可用 | `Capability` 模式裁剪 |
| Android Developers「进度指示器」 | M3 确定性线性进度、trackColor | `pb_link` |
| Android Developers「电视导览」「TV 应用核对清单」 | BACK 一致可预测、退出确认框、D-pad 焦点、5% overscan | 电视端退出对话框 |
| Google「撰写切实可行的错误消息」/ Cove 错误恢复设计 | 哪里错了 / 如何继续 / 如何获取帮助；观察与原因分开 | `CastState` 三段文案 |

## 1.8 真机日志驱动修复

第一份真机导出日志（Android 17 API 37 / AOSP on p34a0）是本轮唯一的事实来源：`只拿到不可信公开屏` 19 次、投屏就绪后 70ms 误判"码流中断，检查 WiFi 连接"、协商 v3 却写 v2、脱敏误伤导出文件名、电视日志一次都没回传、BACK 被吞退出不了。逐条对应：`LinkStatus` 六步状态快照（W5 状态可回读）、`adviceFor` 可操作建议、API>=35 主动降级、`streamBroken(IOException)` 分类、脱敏收窄到配对码上下文、电视端 `onHelloOk` 自动回传、电视端双击 BACK `finish()`。

新增参考：Android Developers「日志信息泄露」的脱敏原则被反向修正——**只掩码敏感字段本身，不能全局掩码数字形态**；scrcpy `Device.java` / `ControlChannel` 的双向控制连接用于"连上即推日志"；Android `KeyEvent` 分发（`dispatchKeyEvent`）不能吞掉 BACK 的系统退出语义。

## 1.7 日志与导出对齐点

| 来源 | 借鉴点 | 本项目 |
|---|---|---|
| scrcpy `server/.../Ln.java` | `Level` 分级 + threshold，同时写 `android.util.Log` 与自建输出 | 两端 `RuntimeLog.java` 的 D/I/W/E、`event()`，系统日志 + 私有文件双输出 |
| scrcpy `ControlChannel` / `DeviceMessageWriter` | 控制 socket 是双向的，设备→客户端消息在同一连接按帧/行发出 | 电视端 `ControlServer.sendLogs()` 在控制 socket 用 JSON 行发 `log_chunk`/`log_end`，不新开端口 |
| scrcpy GitHub #5094 | scrcpy 的 server 日志只打到 stdout/stderr、客户端不感知；本项目要排障就必须显式建一条回传通道 | 主动拉取 + 电视一键推送 + 手机被动接收会话 |
| Android Developers「日志信息泄露」 | "不推荐直接向 logcat 写入日志…需要更详细日志，请使用内部存储并直接管理您自己的日志"；敏感数据脱敏 | 详细日志落 `<filesDir>/logs/`，配对码掩码，logcat 仅留分级摘要 |
| Android Developers「从共享存储空间访问文档和其他文件」 | `ACTION_CREATE_DOCUMENT` 无需存储权限、用户参与选择 | 【另存为文件】 |
| Android Developers「FileProvider」 | `content://` + `FLAG_GRANT_READ_URI_PERMISSION` 临时授权，只暴露指定目录 | `xml/file_paths.xml` 只开 `logs/`；`ACTION_SEND` 一键发送 |
| Android Developers「Logcat 命令行工具」 | 日志系统是环形缓冲区；自建持久化要自己管轮转 | 内存 4000 行环形 + 磁盘 256 KB 轮转两份 |

`tests/chain_sim.py` 新增 4 个日志场景（拉取回传、电视主动推送、v2 电视不支持、丢块检出），并断言合并导出文本同时含两端特征与脱敏；`tests/gate.py` 的 `feature_gate()` 静态确认文件、布局入口、协议版本、埋点数量，且已反向验证"删掉 `sendLogs` 签名必 FAIL"。

## 许可证说明

scrcpy 与 Mika 为 Apache-2.0，Shizuku-API 与 AndroidScreenCaster 为 MIT。本项目借鉴的是设计方案、常量取值与接口范式，实现代码为本项目重新编写；若后续直接引入其源码文件，将按 Apache-2.0 要求保留版权头与 NOTICE。
