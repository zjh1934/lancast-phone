# 第三方代码与设计来源（3.0）

本项目核心链路**直接使用成熟开源实现**，不再手搓轮子。按各自许可证保留声明。

| 项目 | 许可证 | 本项目的用法 |
|---|---|---|
| [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) v4.0 官方服务端 | Apache-2.0, Copyright Genymobile | CI 从 Release 下载 `scrcpy-server-v4.0` 打进 APK `assets`；Shizuku 以 shell 权限 `app_process` 启动，负责后台虚拟屏（`new_display`）、在屏上启动/切换应用（`start_app`）、H.264 编码、音频采集（`audio_source=playback` + `audio_dup`）、`keep_active` 防休眠、触摸/按键注入。控制消息格式按官方协议编码（`Ctl.java`）。 |
| [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) | MIT | `Shizuku.bindUserService(UserServiceArgs, ServiceConnection)` 官方范式；AIDL `destroy()` 事务号 16777114；`ShizukuProvider` 声明；`version(BuildConfig.VERSION_CODE)` 保证升级后 shell 进程用新代码重启。 |
| `zjh1934/bgcast-phone` + `zjh1934/bgcast-tv`（同账号，一轮交付的可用基线） | 本项目所有者自有仓库 | 3.0 整体实现按此基线移植：RelayService 中继、五态回报、配对码重试、UDP 广播发现、手动输入 IP、宫格点图标即投、遥控预览、电视端常驻监听与长按返回结束、诊断日志一键复制。 |

## 与 1.0–2.0 手搓版的差别

旧版只"借鉴"了 scrcpy 的几个 flag / 方法名，实际编码器、虚拟屏、输入注入、协议、状态机全部自写，从未跑通；3.0 把引擎换成官方二进制，自写部分只剩"UI + 中继转发 + 电视端解码播放"，且中继跑在 shell 进程，不依赖手机 App 前台。

## 版本一致性约束

`RelayService.SERVER_VERSION`、CI 的 `SCRCPY_VERSION` 必须一致；升级 scrcpy 前核对 `Proto` 与 `RelayService` 的协议解析及 `Ctl` 的控制消息格式（CI 有静态校验）。
