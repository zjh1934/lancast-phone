# 后台投屏 · 手机端 (lancast-phone)

把手机里的**某一个 App**放到**后台虚拟屏幕**里运行，画面和声音实时推到电视上；
**手机前台照常使用**（刷别的 App、打游戏、息屏都行），随时在手机上换一个 App 投到电视。
和电视端 [lancast-tv](../lancast-tv) 配套。

- 包名固定：`com.lancast.phone`（签名也固定，CI 每次构建都能直接覆盖安装）
- 依赖 [Shizuku](https://github.com/RikkaApps/Shizuku)（你已经有了）；不需要 root
- 引擎是 scrcpy 官方服务端 v4.0（虚拟屏、H.264 编码、音频采集、触摸注入都由它完成），CI 构建时自动下载并打进 APK
- 电视端只做解码播放，体积很小，适合性能一般的电视

## 工作原理

```
手机 App（在后台虚拟屏里运行）
   │  scrcpy-server（Shizuku 以 shell 权限启动：虚拟屏 + H.264 + 音频 + 注入）
   ▼
中继服务 RelayService（同样跑在 shell 进程，不依赖 App 前台）
   ├─ TCP 46888 ──► 电视端（解码 + 播放；遥控器按键回传）
   └─ 本机回环 ──► 手机「遥控/预览」界面（点按/滑动/方向键/输入文字）
```


## 3.0：换成能跑通的引擎（2026-12-17）

此前 1.0–2.0 是手搓 `MediaCodec` + 反射 `DisplayManager`/`VirtualDisplay` + 反射 `InputManager` + 自造协议与状态机，链路一直没跑通。3.0 直接以同账号下 `zjh1934/bgcast-phone` 的一轮交付为基线移植：

- **引擎**用 scrcpy 官方服务端 v4.0（CI 下载发布包打进 `assets`），Shizuku 以 shell 权限启动 `app_process`，`new_display=WxH/DPI` + `start_app=+包名` 一行解决后台虚拟屏、H.264 编码、音频采集、防休眠、触摸/按键注入；中继把三条流转发给电视和手机预览。
- **保留**本项目原有固定包名 `com.lancast.phone`、原有签名 `signing/lancast.jks`、原有固定直链与 `build-N` 订阅源，覆盖安装不换包名不换密钥。
- 端口改到 46888/46889/46890、`scid` 前缀改 `5cc`，与已装的 bgcast 端错开，两个 App 可共存、不会互抢端口或互杀服务端进程。
- 本地门槛：两端 19 个 Java 源文件用 ecj + 真实 API 37 framework 真编译；fake TV + 真实 TCP 收发的端到端 harness 覆盖 hello/会话/配置/帧/音频/心跳、bad-PIN、TV-drop；推送前静态门槛 21/21。

## 下载安装

GitHub Actions 每次推送都会构建，并发布到固定地址（仓库需为 public）：

```
https://github.com/zjh1934/lancast-phone/releases/download/latest/lancast-phone.apk
```

覆盖安装即可升级，不用卸载。

## 使用

1. 先在电视上装好并打开「后台投屏·电视端」（见 lancast-tv）；
2. 手机打开 Shizuku 并启动，然后打开本 App → 点「授权」；
3. 「电视」里会自动出现局域网里的电视，点选它，首次输入电视屏幕上的 6 位配对码；
4. 点任意一个 App → 它在手机后台虚拟屏里启动，电视开始显示；再点别的 App = 切换；
5. 「遥控 / 预览」里可以在手机上看到同样的画面并操作（点按、滑动、方向键、输入中文），电视遥控器的方向键/确定/返回也会转发。
   电视上**长按返回键约 1 秒 = 结束投屏**。

设置里可选画质（720p/1080p）、声音模式、是否「投屏前重启该应用」。

## 小米 / 红米 / HyperOS 注意事项

- 开发者选项里打开 **「USB 调试（安全设置）」**，否则触摸/按键注入会被系统拒绝（scrcpy 官方说明：此项开启后**建议重启一次手机**才能生效）；
- 给本 App **「无限制」电池策略 + 自启动**，否则息屏后可能被系统杀掉；
- 虚拟屏防休眠已启用（scrcpy 4.0 的 `keep_active`），长时间只看不操作也不会黑屏；
- 首次启动允许「读取应用列表」权限，否则应用网格是空的。

## 已知限制

- 部分 App 不支持在副屏/后台屏运行，或检测到副屏就拒绝（银行、部分视频 App）。投屏后一直没画面时，界面会提示并附日志；
- 手机息屏时系统会丢弃注入的触摸，所以遥控前会自动发一次「亮屏」键（画面推流本身不受息屏影响）；
- 声音默认用「播放采集」：个别 App 禁止被采集，这时电视没声音，可在设置里切到「只在电视出声」；
- 升级 scrcpy 版本前，请核对 `Proto` 与 `RelayService` 里的协议解析（版本号在 `RelayService.SERVER_VERSION` 和 CI 的 `SCRCPY_VERSION`，必须一致）。

## 出问题怎么办

主界面设置里有「诊断日志」，点开可一键复制，里面有 scrcpy 服务端的输出和连接过程。

## 致谢

视频/音频/输入引擎使用 [scrcpy](https://github.com/Genymobile/scrcpy)（Apache-2.0，Copyright Genymobile）。
Shizuku 使用 [Shizuku-API](https://github.com/RikkaApps/Shizuku-API)。
