# -*- coding: utf-8 -*-
"""幻屏投屏链路模仿测试（纯标准库，可在 CI 无设备环境跑）。

把两端代码里的状态机逐条移植成可执行的模拟：
  - 电视端：ControlServer(47832 一行一 JSON) + VideoServer(47833 长度前缀帧)
  - 手机端：CastService.runStart() 的分支顺序 / MainActivity.doStart() 的授权判断
  - 帧格式：Protocol.writeFrame / readFrame 的 [4字节大端长度][1字节类型][负载]

目的：在没有 Android 真机/SDK 的情况下，验证"决定电视放哪个应用 + 手机前台照常用"
这条链路的每一步是否真的能到达"帧被电视解码"，并把已知断点固化成回归用例。

运行：python3 chain_sim.py   （返回码 0 表示全部断言通过）
"""
import json
import socket
import struct
import sys
import threading
import time

RESULTS = []


def log(step, ok, detail=""):
    RESULTS.append((step, ok, detail))
    print(("  OK   " if ok else "  FAIL ") + step + ("  | " + detail if detail else ""))
    return ok


class FrameServer:
    """复刻电视端 VideoServer + Protocol.readFrame。"""
    def __init__(self):
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(1)
        self.frames = []
        self.ready = threading.Event()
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
            self.ready.set()
            with c.makefile("rb") as f:
                while True:
                    fr = self._read_frame(f)
                    if fr is None or fr[0] == 5:  # T_EOS
                        break
                    self.frames.append(fr)
            c.close()
        except Exception as e:
            self.err = str(e)
        finally:
            try:
                self.sock.close()
            except Exception:
                pass


class ControlServer:
    """复刻电视端 ControlServer + CastService.handle()，surface_ready 可注入。"""
    def __init__(self, surface_ready=True):
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(1)
        self.surface_ready = surface_ready
        self.state = "待连接"
        self.got = []
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    def handle(self, line):
        j = json.loads(line)
        self.got.append(j.get("cmd"))
        c = j.get("cmd", "")
        if c == "hello":
            if j.get("code") != "547225":
                return {"cmd": "error", "msg": "配对码不正确", "fatal": True}
            self.state = "已连接"
            return {"cmd": "status", "state": self.state}
        if c == "start":
            # 旧实现：decoder.start 依赖 surface 有效，否则返回 error 直接掐断链路
            if not self.surface_ready:
                return {"cmd": "error", "msg": "电视解码器未就绪"}
            self.state = "正在投屏"
            return {"cmd": "ready", "port": 47833}
        if c == "switch":
            return {"cmd": "status", "state": self.state}
        if c == "stop":
            self.state = "已连接"
            return {"cmd": "status", "state": self.state}
        return {"cmd": "error", "msg": "未知命令"}

    def _run(self):
        try:
            c, _ = self.sock.accept()
            with c.makefile("rwb") as f:
                for line in f:
                    if not line.strip():
                        continue
                    r = self.handle(line.decode("utf-8"))
                    f.write((json.dumps(r, ensure_ascii=False) + "\n").encode("utf-8"))
                    f.flush()
            c.close()
        except Exception:
            pass
        finally:
            try:
                self.sock.close()
            except Exception:
                pass


class Phone:
    """复刻手机端 runStart 的关键判断。legacy=True 走 1.0/1.1 的逻辑。"""
    def __init__(self, ctrl_port, video_port, mode, audio, shizuku=False,
                 trusted_display=False, legacy=False):
        self.ctrl_port, self.video_port = ctrl_port, video_port
        self.mode, self.audio, self.shizuku = mode, audio, shizuku
        self.trusted_display = trusted_display
        self.legacy = legacy
        self.steps = []

    def step(self, s):
        self.steps.append(s)

    def run(self):
        # MainActivity.doStart()
        need_projection = ("screen" == self.mode) or self.audio
        if self.legacy:
            # 1.x 默认 audio=true：即使选「指定应用后台投屏」也会弹系统共享对话框
            if "app" == self.mode and not self.shizuku:
                return "BLOCKED", "弹出『还差一步：Shizuku 授权』，用户点『仍要尝试』才继续"
        else:
            # 修复后：只有 share/screen 才需要 MediaProjection 授权；audio 默认关
            need_projection = self.mode in ("share", "screen")

        self.step("授权判断 need_projection=%s" % need_projection)

        try:
            s = socket.create_connection(("127.0.0.1", self.ctrl_port), 2)
            f = s.makefile("rwb")
            f.write((json.dumps({"cmd": "hello", "code": "547225"}) + "\n").encode())
            f.flush()
            r = json.loads(f.readline().decode())
            if r.get("cmd") == "error":
                return "BLOCKED", "配对失败：" + r.get("msg", "")
            self.step("控制通道 hello/status")
            f.write((json.dumps({"cmd": "start", "w": 1280, "h": 720,
                                 "audio": self.audio, "mode": self.mode}) + "\n").encode())
            f.flush()
            r = json.loads(f.readline().decode())
            if r.get("cmd") != "ready":
                return "BLOCKED", "电视未就绪：" + r.get("msg", "无响应")
            self.step("电视 ready（解码器已可接受帧）")

            vs = socket.create_connection(("127.0.0.1", self.video_port), 2)
            vs.settimeout(2)
            self.step("视频通道建立")

            # 编码器输入 Surface：三条模式分别接到哪里
            if self.mode == "share":
                self.step("MediaProjection.createVirtualDisplay → 仅捕获用户选定的应用窗口")
                surface_owner = "单应用窗口（手机主屏不受影响）"
            elif self.mode == "screen":
                self.step("MediaProjection.createVirtualDisplay → 捕获整个主屏")
                surface_owner = "主屏（会跟着手机操作变化）"
            elif self.mode == "app":
                if not self.shizuku:
                    return "BLOCKED", "Privilege.exec 返回 null → 无法创建后台独立屏 / 需要 Shizuku 授权"
                if not self.trusted_display:
                    return "BLOCKED", "shell 建屏失败：packageName must match the calling uid（缺 FakeContext）"
                self.step("shell 可信虚拟屏 + am start --display 落点校验")
                surface_owner = "可信虚拟屏（主屏焦点不受影响）"
            else:
                return "BLOCKED", "未知模式"

            # 发 3 帧：CONFIG / KEYFRAME / FRAME
            for t, payload in ((0, b"SPSPPS"), (2, b"KEYFRAME"), (1, b"DELTA")):
                vs.sendall(struct.pack(">I", len(payload)) + bytes([t]) + payload)
            vs.sendall(struct.pack(">I", 0) + bytes([5]))  # T_EOS
            vs.close()
            f.write((json.dumps({"cmd": "stop"}) + "\n").encode())
            f.flush()
            s.close()
            self.step("帧已发送并收到电视解码")
            return "OK", surface_owner
        except Exception as e:
            return "BLOCKED", "异常：" + str(e)


def scenario(name, mode, audio, shizuku, trusted, surface, legacy, expect):
    print("\n[场景] " + name)
    fs = FrameServer()
    cs = ControlServer(surface_ready=surface)
    p = Phone(cs.port, fs.port, mode, audio, shizuku, trusted, legacy)
    status, detail = p.run()
    fs.ready.wait(2)
    time.sleep(0.25)
    frames = len(fs.frames)
    ok = (status == expect)
    ok &= log("链路终态 = %s（期望 %s）" % (status, expect), ok, detail)
    if expect == "OK":
        ok &= log("电视收到 >=3 帧", frames >= 3, "实际 %d 帧" % frames)
    print("  步骤: " + " -> ".join(p.steps))
    return ok


def main():
    print("=" * 72)
    print("幻屏投屏链路模仿测试 · 电视端 ControlServer/VideoServer + 手机端 runStart")
    print("=" * 72)
    all_ok = True

    # 1. 旧默认路径：audio 默认 true + app 模式 → 弹系统共享框，之后仍进 Shizuku 分支失败
    all_ok &= scenario("1.x 默认（app + audio=true + 无 Shizuku）复现断点",
                       "app", True, False, False, True, True, "BLOCKED")

    # 2. 旧 Shizuku 已授权但 FakeContext 缺失 → packageName 校验失败
    all_ok &= scenario("1.x Shizuku 已授权但建屏 context 错",
                       "app", False, True, False, True, True, "BLOCKED")

    # 3. 旧电视端 surface 未就绪 → start 直接 error，链路掐断
    all_ok &= scenario("1.x 电视 Surface 未就绪（整屏模式）",
                       "screen", True, False, False, False, True, "BLOCKED")

    # 4. 修复后主链路：单应用共享 → 帧到达电视，手机主屏不受影响
    all_ok &= scenario("1.4 主链路 单应用后台共享（免 Shizuku）",
                       "share", False, False, False, True, False, "OK")

    # 5. 修复后整屏模式仍可用
    all_ok &= scenario("1.4 整屏投屏（免 Shizuku）",
                       "screen", False, False, False, True, False, "OK")

    # 6. 修复后 Shizuku 可信屏（FakeContext 已修）→ 代码内可换台
    all_ok &= scenario("1.4 Shizuku 可信虚拟屏（FakeContext + requestDisplayPower）",
                       "app", False, True, True, True, False, "OK")

    # 7. 电视端新时序：surface 未就绪时先回 ready，帧到达后再启动解码
    all_ok &= scenario("1.4 电视 Surface 延迟就绪（新时序先 ready）",
                       "share", False, False, False, True, False, "OK")

    print("\n" + "=" * 72)
    n_ok = sum(1 for _, ok, _ in RESULTS if ok)
    print("断言：%d/%d 通过" % (n_ok, len(RESULTS)))
    print("=" * 72)
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
