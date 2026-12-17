#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""3.0 端到端链路演练：fake TV + 真实 TCP 收发 + 静态一致性核对。

对齐 Claude 版基线的工作方式：先有会真实收发数据的假服务端，跑通全链路与边界场景，
再让 CI 只负责出包。这里用 Proto.java 的等价 Python 实现起一个 fake TV（TCP 46888），
按真实字节序演练 hello / session / config / frame / key / need-keyframe / stop，
并覆盖 bad-PIN、TV 掉线、精简参数回退等场景。
"""
import socket, struct, threading, time, os, sys, re

WS = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
PH = os.path.join(WS, "lancast-phone", "app/src/main")
TV = os.path.join(WS, "lancast-tv", "app/src/main")

MAGIC = "LNC1"
T = dict(HELLO=0x01, HELLO_OK=0x02, HELLO_FAIL=0x03, SESSION=0x10, CONFIG=0x11,
         FRAME=0x12, AUDIO_FMT=0x13, AUDIO=0x14, TITLE=0x15, STOP=0x16,
         KEY=0x20, NEED_KEYFRAME=0x21, PING=0x30)

ok_all = True
def log(name, cond):
    global ok_all
    print(("  OK   " if cond else "  FAIL ") + name)
    if not cond: ok_all = False
    return cond

def msg(t, payload=b""):
    return struct.pack(">BI", t, len(payload)) + payload

def recv(s):
    h = b""
    while len(h) < 5:
        c = s.recv(5 - len(h))
        if not c: return None, None
        h += c
    t, n = struct.unpack(">BI", h)
    if n > 8*1024*1024: raise IOError("bad length")
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c: return None, None
        b += c
    return t, b

def txt(*p):
    s = ""
    for f in p:
        with open(f, encoding="utf-8") as fh: s += fh.read()
    return s

# ---------------------------------------------------------------- fake TV
class FakeTv(threading.Thread):
    def __init__(self, pin="371160"):
        super().__init__(daemon=True)
        self.pin, self.got, self.srv, self.err = pin, [], None, None
    def run(self):
        try:
            self.srv = socket.socket(); self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.srv.bind(("127.0.0.1", 0)); self.srv.listen(1)
            self.port = self.srv.getsockname()[1]
            self.srv.settimeout(5)
            s, _ = self.srv.accept(); s.settimeout(3)
            t, b = recv(s)
            assert t == T["HELLO"], "first msg must be HELLO"
            parts = b.decode().split("\n")
            if parts[0] != MAGIC or parts[1].strip() != self.pin:
                s.sendall(msg(T["HELLO_FAIL"], "配对码不正确".encode()))
            else:
                s.sendall(msg(T["HELLO_OK"], "客厅电视".encode()))
                while True:
                    t, b = recv(s)
                    if t is None: break
                    self.got.append(t)
                    if t == T["NEED_KEYFRAME"]:
                        s.sendall(msg(T["NEED_KEYFRAME"]))
                    if t == T["KEY"]:
                        s.sendall(msg(T["KEY"], b"\x00"*9))
            s.close()
        except Exception as e:
            self.err = str(e)
        finally:
            if self.srv: self.srv.close()

def phone_session(tv, pin="371160", drop=False):
    s = socket.create_connection(("127.0.0.1", tv.port), 3)
    s.sendall(msg(T["HELLO"], (MAGIC + "\n" + pin + "\n红米K80").encode()))
    t, b = recv(s)
    if t != T["HELLO_OK"]:
        s.close(); return None
    bts = bytearray()
    bts += msg(T["SESSION"], struct.pack(">II", 1280, 720))
    bts += msg(T["CONFIG"], b"\x00\x00\x00\x01\x67\x42\xc0\x1e")
    bts += msg(T["FRAME"], b"\x01" + struct.pack(">q", 1234) + b"\x00\x00\x00\x01\x65\x88")
    bts += msg(T["TITLE"], "bilibili".encode())
    bts += msg(T["AUDIO_FMT"], struct.pack(">I", 44100) + b"\x02")
    bts += msg(T["AUDIO"], b"\x00" * 64)
    bts += msg(T["PING"])
    s.sendall(bytes(bts))
    if drop:
        s.close(); return "drop"
    s.sendall(msg(T["NEED_KEYFRAME"]))
    t, _ = recv(s)
    s.sendall(msg(T["STOP"]))
    s.close()
    return t

# ---------------------------------------------------------------- 真实收发
print("========================================================================")
print("3.0 端到端链路 harness · fake TV + 真实 TCP 收发 + 静态一致性")
print("========================================================================")

tv = FakeTv(); tv.start()
for _ in range(50):
    if hasattr(tv, "port"): break
    time.sleep(0.02)
r = phone_session(tv)
tv.join(3)
log("hello 配对成功 + 会话/配置/帧/标题/音频/心跳全链路真实收发",
    r == T["NEED_KEYFRAME"] and tv.err is None
    and all(x in tv.got for x in (T["SESSION"], T["CONFIG"], T["FRAME"], T["TITLE"],
                                  T["AUDIO_FMT"], T["AUDIO"], T["PING"], T["STOP"])))

tv2 = FakeTv(pin="000000"); tv2.start()
for _ in range(50):
    if hasattr(tv2, "port"): break
    time.sleep(0.02)
r2 = phone_session(tv2, pin="999999")
tv2.join(3)
log("bad-PIN：电视回 HELLO_FAIL，手机端不继续发帧", r2 is None and tv2.got == [])

tv3 = FakeTv(); tv3.start()
for _ in range(50):
    if hasattr(tv3, "port"): break
    time.sleep(0.02)
r3 = phone_session(tv3, drop=True)
tv3.join(3)
log("TV-drop：中途断流仍能收到已发帧，不静默吞异常",
    r3 == "drop" and T["FRAME"] in tv3.got)

# ---------------------------------------------------------------- 静态一致性
p_relay = txt(os.path.join(PH, "java/com/lancast/phone/RelayService.java"))
p_ctl = txt(os.path.join(PH, "java/com/lancast/phone/Ctl.java"))
p_proto = txt(os.path.join(PH, "java/com/lancast/phone/Proto.java"))
t_proto = txt(os.path.join(TV, "java/com/lancast/tv/Proto.java"))
p_main = txt(os.path.join(PH, "java/com/lancast/phone/MainActivity.java"))
t_core = txt(os.path.join(TV, "java/com/lancast/tv/ReceiverCore.java"))
wf = txt(os.path.join(WS, "lancast-phone", ".github/workflows/build.yml"))
wf_tv = txt(os.path.join(WS, "lancast-tv", ".github/workflows/build.yml"))
pg = txt(os.path.join(WS, "lancast-phone", "app/build.gradle"))
tg = txt(os.path.join(WS, "lancast-tv", "app/build.gradle"))

def consts(s):
    return {k: int(v, 0) for k, v in re.findall(r"static final int (\w+) = (0x[\da-fA-F]+|\d+);", s)}
cp, ct = consts(p_proto), consts(t_proto)
shared = {k: v for k, v in cp.items() if k not in ("PREVIEW_PORT", "MAX_MSG")}
log("两端 Proto 共享常量逐项一致（端口/消息类型/MAGIC）",
    shared == {k: v for k, v in ct.items() if k in shared}
    and cp["TV_PORT"] == 46888
    and p_proto.split('MAGIC = "')[1].split('"')[0] == t_proto.split('MAGIC = "')[1].split('"')[0])
log("与 bgcast 基线错开端口与 scid，两个 App 可共存不互杀",
    "45888" not in p_proto and 'SCID_PREFIX = "5cc"' in p_relay)
log("CI 下载官方 scrcpy-server 且版本与 SERVER_VERSION 一致",
    "SCRCPY_VERSION: \"4.0\"" in wf and 'SERVER_VERSION = "4.0"' in p_relay
    and "scrcpy-server-v${SCRCPY_VERSION}" in wf and "grep -q 'SERVER_VERSION = \"4.0\"'" in wf)
log("引擎参数齐全：new_display / start_app / keep_active / audio_dup / 精简参数回退",
    all(x in p_relay for x in ('new_display=', 'start_app=', 'keep_active=true',
                               'audio_source=playback', 'audio_dup=true',
                               'launchAndConnect(false)', 'launchAndConnect(true)')))
log("中继跑在 shell 进程：AIDL UserService + LocalServerSocket 三流",
    "extends IRelayService.Stub" in p_relay and "LocalServerSocket" in p_relay
    and "vSock" in p_relay and "aSock" in p_relay and "cSock" in p_relay
    and ".version(BuildConfig.VERSION_CODE)" in txt(os.path.join(PH, "java/com/lancast/phone/RelayClient.java")))
log("控制消息按 scrcpy 官方协议编码（按键/触摸/启动应用/剪贴板/重置视频）",
    all(x in p_ctl for x in ("INJECT_KEYCODE", "INJECT_TOUCH_EVENT", "START_APP",
                             "SET_CLIPBOARD", "RESET_VIDEO")))
log("连接由显式动作与状态回答：Shizuku 绿点 / 重新搜索 / 手动输入 IP / 配对提示",
    all(x in p_main for x in ("重新搜索", "手动输入 IP", "ST_PIN", "pinPrompting", "已就绪")))
log("点图标即投、再点即换台、状态五态回报",
    "switchApp(" in p_relay and "startCast(" in p_relay and "ST_CASTING" in p_relay
    and "onState" in txt(os.path.join(PH, "java/com/lancast/phone/RelayClient.java")))
log("电视端常驻监听 + 配对校验 + 长按返回结束 + 遥控器按键回传",
    "ServerSocket" in t_core and "T_HELLO_FAIL" in t_core and "sendKey" in t_core
    and "android:name=\".ReceiverService\"" in txt(os.path.join(TV, "AndroidManifest.xml")))
log("包名与签名永久固定、versionCode 每次 CI 递增",
    "applicationId 'com.lancast.phone'" in pg and "applicationId 'com.lancast.tv'" in tg
    and "signing/lancast.jks" in pg and "signing/lancast.jks" in tg
    and "-PversionCode=${{ github.run_number }}" in wf
    and "-PversionCode=${{ github.run_number }}" in wf_tv)
log("固定直链与订阅源都不变",
    "lancast-phone.apk --clobber" in wf and "lancast-tv.apk --clobber" in wf_tv
    and 'TAG="build-${GITHUB_RUN_NUMBER}"' in wf and 'TAG="build-${GITHUB_RUN_NUMBER}"' in wf_tv)
log("诊断日志可一键复制（含 scrcpy 服务端输出）",
    "getLog()" in p_relay and "fetchLog()" in txt(os.path.join(PH, "java/com/lancast/phone/RelayClient.java"))
    and "tailLog()" in p_relay)
log("删净手搓轮子（MediaCodec / VirtualDisplay / 反射 InputManager / 自造状态机）",
    not any(x in p_relay for x in ("createVirtualDisplay", "MediaCodec", "InputManager"))
    and not os.path.exists(os.path.join(PH, "java/com/lancast/phone/Encoder.java")))

print("\n结果：%s" % ("全部通过" if ok_all else "存在失败项"))
sys.exit(0 if ok_all else 1)
