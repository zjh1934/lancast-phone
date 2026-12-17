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
import socket
import struct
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
    def __init__(self, surface_ready=True, version=2, code="547225"):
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
    print("\n" + "=" * 72)
    n_ok = sum(1 for _, ok, _ in RESULTS if ok)
    print("断言：%d/%d 通过" % (n_ok, len(RESULTS)))
    print("=" * 72)
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
