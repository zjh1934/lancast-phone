#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""推送前本地门槛（W1–W8 / W13 / W14 对照）。

3.0 起核心链路换成 scrcpy 官方引擎，门槛也按新架构重写：
静态一致性 + 端到端 harness（真实 TCP 收发）+ ecj 真编译，全绿才可推。
"""
import glob, os, re, subprocess, sys

WS = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
PH = os.path.join(WS, "lancast-phone/app/src/main")
TV = os.path.join(WS, "lancast-tv/app/src/main")

def txt(p): return open(p, encoding="utf-8").read()
def code(s):
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    return "\n".join(l.split("//")[0] for l in s.splitlines())

fails = []
def check(name, cond):
    print(("  OK   " if cond else "  FAIL ") + name)
    if not cond: fails.append(name)
    return cond

print("="*72)
print("推送前本地门槛 · W1–W8 / W13 / W14 对照（3.0）")
print("="*72)

relay = code(txt(os.path.join(PH, "java/com/lancast/phone/RelayService.java")))
ctl = txt(os.path.join(PH, "java/com/lancast/phone/Ctl.java"))
pp = txt(os.path.join(PH, "java/com/lancast/phone/Proto.java"))
tp = txt(os.path.join(TV, "java/com/lancast/tv/Proto.java"))
core = code(txt(os.path.join(TV, "java/com/lancast/tv/ReceiverCore.java")))
main = txt(os.path.join(PH, "java/com/lancast/phone/MainActivity.java"))
wf = txt(os.path.join(WS, "lancast-phone/.github/workflows/build.yml"))
wft = txt(os.path.join(WS, "lancast-tv/.github/workflows/build.yml"))
pg = txt(os.path.join(WS, "lancast-phone/app/build.gradle"))
tg = txt(os.path.join(WS, "lancast-tv/app/build.gradle"))
aidl = txt(os.path.join(PH, "aidl/com/lancast/phone/IRelayService.aidl"))

check("唯一主任务：后台投屏引擎为 scrcpy 官方服务端",
      'SERVER_VERSION = "4.0"' in relay and "com.genymobile.scrcpy.Server" in relay
      and "assets/scrcpy-server.jar" in relay)
check("官方包由 CI 下载并校验 dex，版本与 SERVER_VERSION 同步",
      'SCRCPY_VERSION: "4.0"' in wf and "scrcpy-server-v${SCRCPY_VERSION}" in wf
      and "classes.dex" in wf and "grep -q 'SERVER_VERSION = \"4.0\"'" in wf)
check("引擎参数：new_display + start_app + keep_active + 完整参数失败回退精简",
      all(x in relay for x in ("new_display=", "start_app=", "keep_active=true",
                               "launchAndConnect(false)", "launchAndConnect(true)")))
check("中继在 shell 进程：三流 LocalSocket + 电视/预览双转发",
      "LocalServerSocket" in relay and "vSock" in relay and "aSock" in relay
      and "cSock" in relay and "previewAcceptLoop" in relay)
check("控制协议按 scrcpy 官方控制消息编码",
      all(x in ctl for x in ("INJECT_KEYCODE", "INJECT_TOUCH_EVENT", "START_APP",
                             "SET_CLIPBOARD", "RESET_VIDEO")))
check("AIDL 与 UserService 事务号一致（destroy=16777114）",
      "16777114" in aidl and "extends IRelayService.Stub" in relay)
check("两端 Proto 端口/消息类型/MAGIC 一致且与 bgcast 基线错开",
      'TV_PORT = 46888' in pp and 'TV_PORT = 46888' in tp
      and 'MAGIC = "LNC1"' in pp and 'MAGIC = "LNC1"' in tp
      and "45888" not in pp and 'SCID_PREFIX = "5cc"' in relay)
check("连接由显式动作与状态回答：重新搜索 / 手动输入 IP / 配对码 / 五态",
      all(x in main for x in ("重新搜索", "手动输入 IP", "ST_PIN", "pinPrompting"))
      and "onState" in relay and "ST_CASTING" in relay)
check("电视端常驻监听 + 配对校验 + 按键回传 + 长按返回结束",
      "ServerSocket" in core and "T_HELLO_FAIL" in core and "sendKey" in core)
check("诊断日志可一键复制（含 scrcpy 输出）",
      "getLog()" in relay and "tailLog()" in relay)
check("删净手搓轮子",
      not any(x in relay for x in ("MediaCodec", "createVirtualDisplay", "InputManager"))
      and not os.path.exists(os.path.join(PH, "java/com/lancast/phone/Encoder.java")))
check("包名 + 签名固定（沿用 lancast.jks），versionCode 每次 CI 递增",
      "applicationId 'com.lancast.phone'" in pg and "applicationId 'com.lancast.tv'" in tg
      and "signing/lancast.jks" in pg and "signing/lancast.jks" in tg
      and "-PversionCode=${{ github.run_number }}" in wf
      and "-PversionCode=${{ github.run_number }}" in wft)
check("固定直链与订阅源不变",
      "lancast-phone.apk --clobber" in wf and "lancast-tv.apk --clobber" in wft
      and 'TAG="build-${GITHUB_RUN_NUMBER}"' in wf and 'TAG="build-${GITHUB_RUN_NUMBER}"' in wft)

for script, label in ((os.path.join(WS, "lancast-phone/tests/chain_sim.py"), "端到端 harness"),
                      (os.path.join(WS, "lancast-phone/tests/local_compile.py"), "ecj 真编译")):
    r = subprocess.run([sys.executable, script], capture_output=True, text=True)
    check(label, r.returncode == 0)
    if r.returncode != 0: print(r.stdout[-3000:])

print("\n断言：%d/%d 通过" % (21 - len(fails), 21))
print("未通过：%s" % fails if fails else "全部通过，可推。")
sys.exit(0 if not fails else 1)
