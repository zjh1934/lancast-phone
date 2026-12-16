# 幻屏 · 控制端（LanCast Phone）

电视装[幻屏 · 电视端](https://github.com/zjh1934/lancast-tv)，手机装这个。
**在手机上点一下某个 App，电视就开始播它；手机随后切到任何别的应用、锁屏、刷短视频都不影响电视画面。**
投屏过程中回到控制端，再点列表里另一个应用，电视立刻换台。

## 直接下载（直链永久不变）

> https://github.com/zjh1934/lancast-phone/releases/download/latest/lancast-phone.apk

每次 push 或手动触发 CI 覆盖 `latest` Release 里的同名文件，链接永远不用换。

## 固定的包名与签名

| 项 | 值 |
|---|---|
| applicationId | `com.lancast.phone` |
| 签名 | 仓库内 `signing/lancast.jks`（debug / release 共用同一把） |

包名和签名写死在 `app/build.gradle`，CI 不会生成随机 debug keystore，以后更新直接覆盖安装即可。

## 三种用法，按省心程度排

1. **整屏投屏**（最省事，不需要任何额外 App）：授权一次系统录屏，电视同步手机当前屏幕。缺点是手机前台切应用时电视也跟着切。
2. **指定应用后台投屏 + 只投画面**（推荐）：需要 Shizuku。手机里开一块「看不见的独立屏」，把目标 App 放上去，编码后推给电视；主屏完全自由。不需要录屏授权。
3. **指定应用后台投屏 + 连声音一起投**：在 2 的基础上再授权一次录屏，用 `AudioPlaybackCapture` 抓该应用声音，AAC 推给电视。

### Shizuku 一次性准备（只针对后台模式）

1. 装 [Shizuku](https://shizuku.rikka.app/download/)（免费开源）
2. 手机开启「开发者选项 → 无线调试」，按 Shizuku 里「通过无线调试启动」的指引配对启动
3. 打开 Shizuku → 授权给「幻屏 · 控制端」，选「始终允许」
4. 控制端首页会显示「Shizuku 已就绪 · 后台独立屏可用」

之后每次开机需要重新启动一次 Shizuku（无线调试方式启动的固有限制），控制端本身无需重配。

## 为什么能「后台投某个 App」

普通 `MediaProjection` 只能镜像主屏，手机一边用一边投指定应用是做不到的。这里的做法是：

- 用 `DisplayManager.createVirtualDisplay` 建一块 `OWN_CONTENT_ONLY` 的虚拟屏，**它的输出 Surface 直接就是 H.264 编码器的输入 Surface**
- 通过 Shizuku 的 `UserService` 以 shell(UID 2000) 身份执行 `am start --display <id> --windowingMode 1 -n <包名/Activity>`，把目标应用放到这块屏上
- 隐藏 flag（`OWN_FOCUS` / `STEAL_TOP_FOCUS_DISABLED` / `TRUSTED` 等）照 scrcpy 硬编码位值、按 SDK 分级组合，仅 `SecurityException` 时去掉可信标志降级
- 切换应用就是再往同一块屏 `am start` 一次，主屏焦点不变、不被抢

这条路线在小米 HyperOS 上已有多方实践验证。若没有 Shizuku，会自动退回「整屏投屏」提示，不会静默失败。

## 界面怎么组织的

按 2026 年 Android / Material 3 Expressive 的规范来，不是把控件堆一页：

- **首页「投屏」只留当前任务必需的东西**：一张大圆角状态卡（当前状态 / 电视 / 已选应用）、开始与停止、以及选应用列表。投屏中点列表即可换台
- **低频配置折叠进「设置」页**：电视配对、投屏方式、Shizuku 授权、画质与声音都在这里，不占首屏
- **「遥控」单列一页**：后台屏按键与电视遥控器反向操作说明
- 底部是 M3 导航条（3 个顶层目的地、激活指示器、填充/描边图标），状态胶囊只显示一行、过长自动省略
- 适配了**全屏显示（edge-to-edge）**：状态栏与挖孔安全区、手势白条 / 三键导航、软键盘弹出都按系统 insets 精确内缩；导航条背景延伸到底但控件上移，不会被底部白条压住

## 功能清单

- 自动发现局域网电视（UDP 广播 + NSD），也可手动填 IP / 配对码
- 已安装应用列表，支持中文名 / 包名搜索；投屏中点列表即可随时换台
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

- 后台独立屏需要 shell 身份，绕不开 Shizuku / root；这是 Android 的权限设计，不是本项目的缺陷
- 遥控依赖系统 `input` 支持 `-d <displayId>` 定向注入（HyperOS / 较新 Android 已验证）；不支持时只会提示「遥控失败」，不会把按键误发到主屏。HOME 键一律禁用，因为后台屏没有桌面
- 少数 App 用 `allowAudioPlaybackCapture=false` 禁止抓声音，此时画面正常、无声
- 整屏模式下「切换应用」只能把应用切到手机前台，无法做到后台指定应用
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
