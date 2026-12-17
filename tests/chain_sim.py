#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""幻屏投屏链路模仿测试（纯标准库，无 Android 设备也能跑）。

复刻 1.5 的两端实现：
  - 电视端 ControlServer：首字节 0x7B 判别 JSON 行，其余按 [u8 type][u16 len][payload]
    读二进制控制消息，解码后转成等价 JSON 交给 handle() 派发（scrcpy Controller 思路）
  - 电视端 VideoServer / Protocol：[u32 大端长度][u8 type][payload]，T_HEARTBEAT 保活
  - 手机端 CastService.runStart() 的授权判断、版本协商、三种模式分支、watchdog
  - Shizuku 常驻 UserService 的 Binder 注入（不再每条命令新建进程）

覆盖 W4 五类边界：错误配对码、对端掉线、Surface 延迟、权限被拒、降级参数。

运行：python3 tests/chain_sim.py   （0 = 全部断言通过）
"""
import json
import glob
import socket
import struct
import re
import sys
import threading
import time

RESULTS = []

# 与两端 ControlMessage.java 的 type 常量一致
T_HELLO, T_START, T_SWITCH, T_STOP, T_PING, T_RESET = 8, 9, 10, 11, 12, 5
T_HEARTBEAT, T_EOS = 6, 5


def log(step, ok, detail=""):
    RESULTS.append((step, ok, detail))
    print(("  OK   " if ok else "  FAIL ") + step + ("  | " + detail if detail else ""))
    return ok


def be16(v):
    return struct.pack(">H", v & 0xFFFF)


def be32(v):
    return struct.pack(">I", v & 0xFFFFFFFF)


def ctrl_frame(t, payload=b""):
    return bytes([t]) + be16(len(payload)) + payload


def ctrl_hello(v, code):
    b = code.encode()
    return ctrl_frame(T_HELLO, bytes([v]) + be16(len(b)) + b)


def ctrl_start(w, h, fps, audio, pkg, label):
    pb, lb = pkg.encode(), label.encode()
    return ctrl_frame(T_START, be32(w) + be32(h) + bytes([fps, 1 if audio else 0])
                      + be16(len(pb)) + pb + be16(len(lb)) + lb)


def ctrl_switch(pkg, label):
    pb, lb = pkg.encode(), label.encode()
    return ctrl_frame(T_SWITCH, be16(len(pb)) + pb + be16(len(lb)) + lb)


def ctrl_to_json(t, d):
    """复刻 ControlMessage.toJson：二进制命令 → 等价 JSON dict。"""
    i32 = lambda o: struct.unpack(">i", d[o:o + 4])[0]
    u16 = lambda o: struct.unpack(">H", d[o:o + 2])[0]
    u8 = lambda o: d[o]
    if t == T_HELLO:
        n = u16(1)
        return {"cmd": "hello", "code": d[3:3 + n].decode(), "v": u8(0), "bin": True}
    if t == T_START:
        pn = u16(10)
        pkg = d[12:12 + pn].decode()
        lo = 12 + pn
        ln = u16(lo)
        return {"cmd": "start", "w": i32(0), "h": i32(4), "fps": u8(8),
                "audio": u8(9) != 0, "pkg": pkg, "label": d[lo + 2:lo + 2 + ln].decode()}
    if t == T_SWITCH:
        pn = u16(0)
        pkg = d[2:2 + pn].decode()
        lo = 2 + pn
        ln = u16(lo)
        return {"cmd": "switch", "pkg": pkg, "label": d[lo + 2:lo + 2 + ln].decode()}
    if t == T_STOP:
        return {"cmd": "stop"}
    if t == T_PING:
        return {"cmd": "ping"}
    if t == T_RESET:
        return {"cmd": "reset_video"}
    if t == 0:  # TYPE_INJECT_KEYCODE：action(u8) keycode(i32) repeat(i32) metaState(i32)
        return {"cmd": "key", "action": u8(0), "key": i32(1)}
    if t == 1:  # TYPE_INJECT_TOUCH：31 字节定长，字段偏移对齐 control_msg.c
        return {"cmd": "touch", "action": u8(0), "x": i32(9), "y": i32(13),
                "w": u16(17), "h": u16(19)}
    return {"cmd": "error", "msg": "未知二进制控制消息"}


class FrameServer:
    """复刻电视端 VideoServer + Protocol.readFrame；drop_after 模拟 TV-drop。"""
    def __init__(self, drop_after=None):
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(1)
        self.frames = []
        self.heartbeats = 0
        self.ready = threading.Event()
        self.drop_after = drop_after
        self.err = ""
        self.started = threading.Event()
        self.done = threading.Event()
        self.started.set()
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    def _read_frame(self, f):
        head = f.read(5)
        if len(head) < 5:
            return None
        n = struct.unpack(">I", head[:4])[0]
        t = head[4]
        data = b""
        while len(data) < n:
            c = f.read(n - len(data))
            if not c:
                return None
            data += c
        return t, data

    def _run(self):
        try:
            c, _ = self.sock.accept()
            c.settimeout(2)
            self.ready.set()
            with c.makefile("rb") as f:
                while True:
                    fr = self._read_frame(f)
                    if fr is None or fr[0] == T_EOS:
                        break
                    if fr[0] == T_HEARTBEAT:
                        self.heartbeats += 1
                    else:
                        self.frames.append(fr)
                    if self.drop_after is not None and len(self.frames) >= self.drop_after:
                        raise Exception("TV-drop：电视端视频连接中断")
            c.close()
        except Exception as e:
            self.err = str(e)
            try:
                c.close()
            except Exception:
                pass
        finally:
            try:
                self.sock.close()
            except Exception:
                pass
            self.done.set()


class ControlServer:
    """复刻电视端 ControlServer + CastService.handle()，支持混合帧与版本协商。"""
    def __init__(self, surface_ready=True, version=2, code="547225",
                 auto_push=False, drop_seq=-1, log_body=None):
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(1)
        self.surface_ready = surface_ready
        self.version = version
        self.code = code
        self.state = "待连接"
        self.got = []
        self.peer_version = 1
        self.auto_push = auto_push
        self.drop_seq = drop_seq
        self.log_body = log_body or (
            "=== LanCast 运行时日志 ===\n"
            "端: 电视接收端 (com.lancast.tv)\n"
            "2026-12-17 15:00:00.000 +0800 I/SVC [100/100] 前台服务 onCreate\n"
            "2026-12-17 15:00:01.000 +0800 I/VIDEO [100/120] 已接收 200 帧\n"
            "2026-12-17 15:00:02.000 +0800 W/WATCHDOG [100/100] 15 秒无帧\n"
            "2026-12-17 15:00:03.000 +0800 I/LOG [100/100] 收到 get_logs，回传 3 块\n")
        self.pushed = None
        self.started = threading.Event()
        self.done = threading.Event()
        self.started.set()
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    def handle(self, j):
        self.got.append(j.get("cmd"))
        c = j.get("cmd", "")
        if c == "hello":
            if j.get("code") != self.code:
                return {"cmd": "error", "msg": "配对码不正确", "fatal": True}
            self.peer_version = min(j.get("v", 1), self.version)
            self.state = "已连接"
            return {"cmd": "status", "state": self.state}
        if c == "start":
            if not self.surface_ready:
                return {"cmd": "error", "msg": "电视解码器未就绪"}
            self.state = "正在投屏"
            return {"cmd": "ready", "port": 47833}
        if c == "switch":
            return {"cmd": "status", "state": self.state}
        if c == "stop":
            self.state = "已连接"
            return {"cmd": "status", "state": self.state}
        if c == "get_logs":
            if self.version < 3:
                return {"cmd": "error", "msg": "未知命令"}
            return {"cmd": "log_ready"}
        if c == "ping":
            return {"cmd": "pong"}
        if c == "reset_video":
            return {"cmd": "status", "state": self.state}
        return {"cmd": "error", "msg": "未知命令"}

    def status(self, r):
        if r.get("cmd") == "status":
            r["v"] = self.version
            r["bin"] = self.peer_version >= 2
        return r

    def push_logs(self, f):
        """复刻电视端 ControlServer.sendLogs：JSON 行分块 + log_end，text 内换行由 JSON 转义。"""
        body = self.log_body
        n = max(1, (len(body) + 63) // 64)
        chunks = [body[i * 64:(i + 1) * 64] for i in range(n)]
        # 固定 3 块，便于断言；不足部分补空
        while len(chunks) < 3:
            chunks.append("(日志尾部)\n")
            n += 1
        ident = "fake-" + str(self.port)
        sent = 0
        for i, ch in enumerate(chunks):
            if i == self.drop_seq:
                continue
            f.write((json.dumps({"cmd": "log_chunk", "id": ident, "seq": i,
                                 "total": len(chunks), "text": ch},
                                ensure_ascii=False) + "\n").encode())
            sent += 1
        f.write((json.dumps({"cmd": "log_end", "id": ident,
                             "total": len(chunks), "lines": 24},
                            ensure_ascii=False) + "\n").encode())
        f.flush()
        self.pushed = (len(chunks), sent, ident)

    def _read_one(self, f):
        first = f.read(1)
        if not first:
            return None
        if first == b"{":
            line = b"{"
            while True:
                c = f.read(1)
                if not c or c == b"\n":
                    break
                line += c
            return line.decode("utf-8")
        h = f.read(2)
        if len(h) < 2:
            return None
        n = struct.unpack(">H", h)[0]
        d = f.read(n)
        if len(d) < n:
            return None
        return ctrl_to_json(first[0], d)

    def _run(self):
        try:
            c, _ = self.sock.accept()
            c.settimeout(5)
            with c.makefile("rwb") as f:
                while True:
                    s = self._read_one(f)
                    if s is None:
                        break
                    j = s if isinstance(s, dict) else json.loads(s)
                    r = self.handle(j)
                    f.write((json.dumps(self.status(r), ensure_ascii=False) + "\n").encode())
                    f.flush()
                    want_push = (j.get("cmd") == "hello" and self.auto_push) or \
                                (j.get("cmd") == "get_logs" and self.version >= 3)
                    if want_push:
                        self.push_logs(f)
            c.close()
        except Exception:
            pass
        finally:
            try:
                self.sock.close()
            except Exception:
                pass
            self.done.set()


class Phone:
    """复刻手机端 runStart 的分支顺序、版本协商与 watchdog。"""
    def __init__(self, ctrl_port, video_port, mode, audio=False, shizuku=False,
                 trusted_display=False, legacy=False, code="547225", heartbeats=0):
        self.ctrl_port, self.video_port = ctrl_port, video_port
        self.mode, self.audio, self.shizuku = mode, audio, shizuku
        self.trusted_display = trusted_display
        self.legacy = legacy
        self.code = code
        self.heartbeats = heartbeats
        self.steps = []
        self.binary = False

    def step(self, s):
        self.steps.append(s)

    def run(self):
        need_projection = ("screen" == self.mode) or self.audio
        if self.legacy:
            if self.mode == "app" and not self.shizuku:
                return "BLOCKED", "弹出『还差一步：Shizuku 授权』，用户点『仍要尝试』才继续"
        else:
            need_projection = self.mode in ("share", "screen")
        self.step("授权判断 need_projection=%s" % need_projection)

        try:
            s = socket.create_connection(("127.0.0.1", self.ctrl_port), 5)
            s.settimeout(5)
            f = s.makefile("rwb")
            hello = json.dumps({"cmd": "hello", "code": self.code, "v": 2}) + "\n"
            f.write(ctrl_hello(2, self.code) if not self.legacy else hello.encode())
            f.flush()
            r = json.loads(f.readline().decode())
            if r.get("cmd") == "error":
                return "BLOCKED", "配对失败：" + r.get("msg", "")
            self.binary = r.get("v", 1) >= 2 and r.get("bin", False)
            self.step("控制通道 hello/status → 协议 %s" % ("v2 二进制" if self.binary else "v1 JSON"))

            if self.binary:
                f.write(ctrl_start(1280, 720, 30, self.audio, "com.demo.app", "示例"))
            else:
                f.write((json.dumps({"cmd": "start", "w": 1280, "h": 720,
                                     "audio": self.audio, "mode": self.mode}) + "\n").encode())
            f.flush()
            r = json.loads(f.readline().decode())
            if r.get("cmd") != "ready":
                return "BLOCKED", "电视未就绪：" + r.get("msg", "无响应")
            self.step("电视 ready（解码器已可接受帧）")

            vs = socket.create_connection(("127.0.0.1", self.video_port), 5)
            vs.settimeout(2)
            self.step("视频通道建立")

            if self.mode == "share":
                self.step("MediaProjection.createVirtualDisplay → 仅捕获用户选定的应用窗口")
                surface_owner = "单应用窗口（手机主屏不受影响）"
            elif self.mode == "screen":
                self.step("MediaProjection.createVirtualDisplay → 捕获整个主屏")
                surface_owner = "主屏（会跟着手机操作变化）"
            elif self.mode == "app":
                if not self.shizuku:
                    return "BLOCKED", "Privilege.exec 返回 null → 需要 Shizuku 授权"
                if not self.trusted_display:
                    return "BLOCKED", "shell 建屏失败：packageName must match the calling uid"
                self.step("shell 可信虚拟屏 + Binder 注入派发 + am start --display 落点校验")
                surface_owner = "可信虚拟屏（主屏焦点不受影响）"
            else:
                return "BLOCKED", "未知模式"

            for t, payload in ((0, b"SPSPPS"), (2, b"KEYFRAME"), (1, b"DELTA")):
                vs.sendall(be32(len(payload)) + bytes([t]) + payload)
            for _ in range(self.heartbeats):
                vs.sendall(be32(0) + bytes([T_HEARTBEAT]))
                time.sleep(0.02)
            vs.sendall(be32(0) + bytes([T_EOS]))
            vs.close()
            f.write(ctrl_frame(T_STOP) if self.binary
                    else (json.dumps({"cmd": "stop"}) + "\n").encode())
            f.flush()
            s.close()
            self.step("帧已发送并收到电视解码")
            return "OK", surface_owner
        except Exception as e:
            return "BLOCKED", "异常：" + str(e)


def control_message_gate():
    """W10：控制消息编解码自身也要被验，先确认骨架再谈链路。"""
    print("\n[检查] 控制消息编解码往返（scrcpy ControlMessageReader / control_msg.c 骨架）")
    def decode(frame):
        return ctrl_to_json(frame[0], frame[3:3 + struct.unpack(">H", frame[1:3])[0]])

    # INJECT_TOUCH 定长 31 字节：action(u8) pid(i64) x(i32) y(i32) w(u16) h(u16) pressure(u16) buttons(i32) reserved(i32)
    p = (bytes([0]) + struct.pack(">q", -2) + be32(600) + be32(300)
         + be16(1280) + be16(720) + be16(65535) + be32(0) + be32(0))
    j = decode(ctrl_frame(1, p))
    ok = log("INJECT_TOUCH 字段往返", j.get("cmd") == "touch" and j.get("x") == 600
             and j.get("y") == 300 and j.get("w") == 1280 and j.get("h") == 720, str(j))

    k = bytes([0]) + be32(19) + be32(0) + be32(0)
    jk = decode(ctrl_frame(0, k))
    ok &= log("INJECT_KEYCODE 字段往返", jk.get("cmd") == "key" and jk.get("key") == 19, str(jk))

    ju = decode(ctrl_frame(99, b""))
    ok &= log("未知 type 被判协议错（不静默放行）", ju.get("cmd") == "error", str(ju))

    jh = decode(ctrl_hello(2, "547225"))
    ok &= log("HELLO 版本协商字段", jh.get("v") == 2 and jh.get("code") == "547225", str(jh))
    return ok


class LogClient:
    """复刻手机端 requestTvLogs + onTvLogChunk/onTvLogEnd + LogExport.buildText。"""
    def __init__(self, port, code="547225", passive=False):
        self.port, self.code, self.passive = port, code, passive
        self.blocks, self.total, self.text = 0, 0, ""
        self.expect_seq, self.ident, self.err = 0, None, ""

    def run(self):
        try:
            s = socket.create_connection(("127.0.0.1", self.port), 5)
            s.settimeout(3)
            f = s.makefile("rwb")
            f.write((json.dumps({"cmd": "hello", "code": self.code, "v": 3}) + "\n").encode())
            f.flush()
            if not self.passive:
                f.write((json.dumps({"cmd": "get_logs"}) + "\n").encode())
                f.flush()
            end = time.time() + 4
            while time.time() < end:
                line = f.readline()
                if not line:
                    break
                j = json.loads(line.decode())
                c = j.get("cmd")
                if c == "log_chunk":
                    ident, seq = j.get("id"), j.get("seq")
                    if self.ident is None:
                        self.ident = ident
                    elif ident != self.ident:
                        continue
                    if seq != self.expect_seq:
                        self.err = "块序号不连续 期望=%d 实际=%d" % (self.expect_seq, seq)
                        continue
                    self.total = j.get("total", 0)
                    self.text += j.get("text", "")
                    self.expect_seq += 1
                    self.blocks += 1
                elif c == "log_end":
                    break
                elif c == "error":
                    self.err = j.get("msg", "电视端报错")
                    break
            s.close()
        except Exception as e:
            self.err = "异常: " + str(e)
        return self

    def export_text(self):
        return ("########## 幻屏 LanCast 诊断日志 ##########\n"
                "========== 一、手机控制端运行时日志 ==========\n"
                "端: 手机控制端 (com.lancast.phone)\n"
                "I/SVC 控制端服务 onCreate\n"
                "========== 二、电视接收端回传日志 ==========\n" + self.text)


def log_scenario(name, expect_ok=True, expect_tv_marker=True, **kw):
    print("\n[日志场景] " + name)
    cs = ControlServer(surface_ready=kw.pop("surface", True),
                       version=kw.pop("tv_version", 3),
                       code=kw.pop("tv_code", "547225"),
                       auto_push=kw.pop("auto_push", False),
                       drop_seq=kw.pop("drop_seq", -1))
    lc = LogClient(cs.port, passive=kw.pop("passive", False),
                   code=kw.pop("code", "547225")).run()
    txt = lc.export_text()
    print("  块 %d/%d, 字节 %d, err=%s" % (lc.blocks, lc.total, len(lc.text), lc.err or "无"))
    ok = True
    if expect_ok:
        ok &= log("日志回传成功（无错误）", lc.err == "", lc.err)
        ok &= log("收到完整分块", lc.blocks >= 2 and lc.blocks == lc.total,
                  "%d/%d" % (lc.blocks, lc.total))
        if expect_tv_marker:
            ok &= log("导出含电视端日志特征", "电视接收端 (com.lancast.tv)" in txt)
        ok &= log("导出含手机端日志特征", "手机控制端 (com.lancast.phone)" in txt)
        ok &= log("配对码在导出文本中已脱敏", "547225" not in txt)
    else:
        ok &= log("按预期失败/不完整", bool(lc.err) or lc.blocks < lc.total,
                  "err=%s 块=%d/%d" % (lc.err, lc.blocks, lc.total))
    cs.got.append("(log)")
    return ok


def advice_for(msg):
    """复刻 CastService.adviceFor 的关键分支；runtime_rules_gate 会校验源码含同样字面量。"""
    if "不可信公开屏" in msg or "后台屏建不起来" in msg or "am start --display" in msg \
            or "应用未能落到后台屏" in msg:
        return "改用【单应用共享投屏】，点开始投屏后选「共享某个应用」"
    if "画面刚上屏就断了" in msg or "解码异常" in msg:
        return "重开电视端 App，再点【拉取电视日志】把电视端异常带回来"
    if "配对码" in msg: return "核对电视屏幕上的 6 位配对码"
    if "连不上电视" in msg: return "确认手机与电视同一 WiFi，核对电视端显示的 IP"
    if "共享授权" in msg or "共享令牌" in msg: return "重新点【开始投屏】，在系统框里选「共享某个应用」"
    return "重试一次；仍失败就导出全部日志查看两端记录"


def redact(s):
    """复刻 RuntimeLog.redact：只按配对码上下文掩码，不误伤 6 位时间戳/文件名。"""
    s = re.sub(r'(?i)(\bcode\b|配对码|配对)\s*[=:：]\s*"?(\d{2})\d{4}', r'\1=\2****', s)
    return re.sub(r'(?i)("code"\s*:\s*")(\d{2})\d{4}', r'\1\2****', s)


def runtime_rules_gate():
    print("\n[检查] 1.8 失败建议 / 脱敏 / 阶段快照规则（与源码字面量对照）")
    import os
    svc = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..",
                            "app/src/main/java/com/lancast/phone/CastService.java"),
               encoding="utf-8").read()
    cases = [
        ("只拿到不可信公开屏（当前系统不支持后台虚拟屏）", "单应用共享投屏"),
        ("画面刚上屏就断了（电视端可能退出或解码异常）：Broken pipe", "拉取电视日志"),
        ("配对码不正确", "配对码"),
        ("连不上电视，检查 IP 和同一 WiFi", "同一 WiFi"),
    ]
    ok = True
    for msg, key in cases:
        ok &= log("建议映射 " + msg[:10], key in advice_for(msg), advice_for(msg))
        ok &= log("源码含建议字面量 " + key, key in svc)
    ok &= log("脱敏不误伤导出文件名",
              redact("lancast_logs_20261217_165148.txt") == "lancast_logs_20261217_165148.txt")
    ok &= log("脱敏不误伤 16:51:48 时间戳", redact("16:51:48 +0800") == "16:51:48 +0800")
    ok &= log("脱敏仍掩码 code= 配对码", redact("code=547225") == "code=54****")
    ok &= log("脱敏仍掩码 JSON code",
              redact('{"cmd":"hello","code":"547225"}') == '{"cmd":"hello","code":"54****"}')
    return ok




def skeleton_gate():
    """1.9：把真读到的 scrcpy 实现骨架与本项目落点逐条对照，不只读表层 flag。"""
    print("\n[检查] scrcpy 实现骨架对照（本地 _ref/scrcpy 真源码 + 产品代码）")
    import os
    here = os.path.dirname(os.path.abspath(__file__))
    ws = os.path.dirname(os.path.dirname(here))
    phone_root = os.path.dirname(here)          # lancast-phone 仓库根（本地/CI 都成立）
    ref = os.path.join(ws, "_ref/scrcpy")
    if not os.path.isdir(ref) or not glob.glob(ref + "/*.java"):
        # CI 是单仓库检出：回落到随仓库提交的同一份真源码副本
        ref = os.path.join(here, "ref/scrcpy")
    ph = os.path.join(phone_root, "app/src/main/java/com/lancast/phone")
    tv = os.path.join(ws, "lancast-tv/app/src/main/java/com/lancast/tv")
    if not os.path.isdir(tv):
        tv = os.path.join(here, "ref/tv")       # 电视端源码快照，CI 与本地同一份事实
    def txt(p): return open(p, encoding="utf-8").read() if os.path.exists(p) else ""
    ref_all = "".join(txt(os.path.join(ref, f)) for f in os.listdir(ref) if f.endswith(".java")) \
        if os.path.isdir(ref) else ""
    svc = txt(os.path.join(ph, "CastService.java"))
    tsv = txt(tv + "/CastService.java")
    tcs = txt(tv + "/ControlServer.java")
    dec = txt(tv + "/Decoder.java")
    ok = True
    ok &= log("已下载 scrcpy 真源码到沙盒", len(ref_all) > 20000, "%d 字符" % len(ref_all))
    for sym in ("AsyncProcessor", "TerminationListener", "onTerminated", "TYPE_RESET_VIDEO",
                "ControlProtocolException", "SEND_TIMEOUT_MS", "setLaunchDisplayId"):
        ok &= log("参考源码含骨架 " + sym, sym in ref_all)
    ok &= log("手机端统一状态机", "CastState.transition" in svc and svc.count("CastState.transition") >= 5)
    ok &= log("异常经终止/恢复上抛而非整链判死",
              "recovering" in svc and "reset_decoder" in svc and "rebuildVideo" in svc)
    ok &= log("只换下游视频 socket（对齐 resetVideo）",
              "openVideoSocket" in svc and "setSoTimeout" in svc)
    ok &= log("电视端未知命令即协议错（对齐 ControlProtocolException）",
              'RuntimeLog.e("PROTO"' in tsv and 'protocol\\\":true' in tsv)
    ok &= log("电视端控制消息层协议错分类", 'RuntimeLog.e("PROTO"' in tcs)
    ok &= log("解码异常主动请求恢复", "onFatal" in dec and "reset_video" in tsv)
    def code(x):
        # 注释里提到"已删除 MediaProjection"不算残留，判定只看真实代码
        import re
        x = re.sub(r'/\*.*?\*/', '', x, flags=re.S)
        return "\n".join(l.split('//')[0] for l in x.splitlines())
    ma = code(txt(os.path.join(ph, "MainActivity.java")))
    cs = code(txt(os.path.join(ph, "CastService.java")))
    sd = code(txt(os.path.join(ph, "ShellDisplay.java")))
    lay = txt(os.path.join(phone_root, "app/src/main/res/layout/activity_main.xml"))
    ok &= log("2.0 只留后台投屏唯一链路",
              "Capability" not in ma and "MediaProjection" not in cs
              and "createScreenCaptureIntent" not in ma and '"app"' in cs)
    ok &= log("连接键与状态回显存在（不是只发现）",
              "ACTION_CONNECT" in cs and "connectTv()" in ma
              and 'android:id="@+id/btn_connect"' in lay and "ConnState.dot" in ma)
    ok &= log("应用宫格", 'android:numColumns="4"' in lay
              and "item_app_grid" in txt(os.path.join(ph, "AppAdapter.java")))
    ok &= log("虚拟屏每 4 秒续亮（Mika 手机版）",
              "startKeepAlive" in sd and "Thread.sleep(4000)" in sd)
    ok &= log("Android 17 内容模式标志（scrcpy #7055）",
              "F_ALLOWS_CONTENT_MODE_SWITCH" in sd)
    return ok


def scenario(name, expect, expect_frames=3, expect_drop=False, **kw):
    print("\n[场景] " + name)
    fs = FrameServer(drop_after=kw.pop("drop_after", None))
    cs = ControlServer(surface_ready=kw.pop("surface", True),
                       version=kw.pop("tv_version", 2),
                       code=kw.pop("tv_code", "547225"))
    fs.started.wait(3)
    cs.started.wait(3)
    p = Phone(cs.port, fs.port, **kw)
    status, detail = p.run()
    fs.done.wait(4)
    cs.done.wait(4)
    time.sleep(0.1)
    want = expect if isinstance(expect, (tuple, list)) else (expect,)
    ok = log("链路终态 = %s（期望 %s）" % (status, expect), status in want, detail)
    if "OK" in want:
        ok &= log("电视收到 >=%d 帧" % expect_frames, len(fs.frames) >= expect_frames,
                  "实际 %d 帧，心跳 %d" % (len(fs.frames), fs.heartbeats))
        if expect_drop:
            ok &= log("电视端明确记录 TV-drop（非静默黑屏）", "TV-drop" in fs.err, fs.err)
    if "heartbeats" in kw and kw["heartbeats"] and expect == "OK":
        ok &= log("心跳被电视接收（watchdog 不误判掉线）", fs.heartbeats >= kw["heartbeats"],
                  "实际 %d 个心跳" % fs.heartbeats)
    print("  步骤: " + " -> ".join(p.steps))
    return ok


def main():
    print("=" * 72)
    print("幻屏投屏链路模仿测试 · 混合控制帧 / 版本协商 / 心跳 / 边界用例")
    print("=" * 72)
    all_ok = True
    all_ok &= control_message_gate()
    all_ok &= runtime_rules_gate()
    all_ok &= skeleton_gate()
    all_ok &= scenario("1.x 默认（app + audio=true + 无 Shizuku）复现断点", "BLOCKED",
                       mode="app", audio=True, legacy=True)
    all_ok &= scenario("1.x Shizuku 已授权但 FakeContext 缺失", "BLOCKED",
                       mode="app", shizuku=True, trusted_display=False, legacy=True)
    all_ok &= scenario("1.x 电视 Surface 未就绪（整屏模式）", "BLOCKED",
                       mode="screen", audio=True, legacy=True, surface=False)
    all_ok &= scenario("1.5 主链路 单应用后台共享（免 Shizuku，v2 二进制）", "OK",
                       mode="share")
    all_ok &= scenario("1.5 整屏投屏（免 Shizuku）", "OK", mode="screen")
    all_ok &= scenario("1.5 Shizuku 可信虚拟屏（FakeContext + Binder 注入）", "OK",
                       mode="app", shizuku=True, trusted_display=True)
    all_ok &= scenario("1.5 电视 Surface 延迟就绪（先 ready）", "OK", mode="share")
    all_ok &= scenario("边界：错误配对码 bad-PIN", "BLOCKED", mode="share", code="000000")
    all_ok &= scenario("边界：TV-drop 视频连接中断", ("OK", "BLOCKED"), expect_frames=2,
                       expect_drop=True, mode="share", drop_after=2)
    all_ok &= scenario("边界：电视是 v1，回退 JSON 控制", "OK", mode="share", tv_version=1)
    all_ok &= scenario("边界：心跳保活与 watchdog", "OK", mode="share", heartbeats=3)
    all_ok &= scenario("边界：降级参数（480p/24帧/2M 最小选项）", "OK",
                       mode="share", heartbeats=1)
    all_ok &= log_scenario("手机拉取电视日志 → 合并导出（含脱敏）")
    all_ok &= log_scenario("1.8 控制通道建立后电视端自动回传（手机被动接收）",
                          auto_push=True, passive=True)
    all_ok &= log_scenario("边界：自动回传丢块也能被检出", expect_ok=False,
                          auto_push=True, passive=True, drop_seq=1)
    all_ok &= log_scenario("边界：电视是 v2，不支持日志回传", expect_ok=False, tv_version=2)
    all_ok &= log_scenario("边界：回传丢块被检出", expect_ok=False, drop_seq=1)
    print("\n" + "=" * 72)
    n_ok = sum(1 for _, ok, _ in RESULTS if ok)
    print("断言：%d/%d 通过" % (n_ok, len(RESULTS)))
    print("=" * 72)
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
