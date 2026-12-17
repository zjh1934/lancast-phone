#!/usr/bin/env python3
"""推送前本地门槛（W1–W8 的可执行清单）。

学 scrcpy 生态的做法：编译门槛在实现之后、推送之前，且在本地。
  1. 用 javalang 对两端全部 .java 做语法/AST 解析（等价于 stub 编译前的语法门槛）
  2. 静态检查：字符字面量、注释/括号平衡、R.id 引用完整性、疑似未声明局部变量
  3. 跑 tests/chain_sim.py 端到端链路 harness
  4. 打印 W1–W8 对照清单

用法：python3 tests/gate.py  （退出码 0 = 可推）
"""
import glob
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TV = os.path.join(os.path.dirname(ROOT), "lancast-tv")
PHONE = ROOT
FAIL = []


def check(name, ok, detail=""):
    print(("  OK   " if ok else "  FAIL ") + name + ("  | " + detail if detail else ""))
    if not ok:
        FAIL.append(name)


def java_files():
    return sorted(glob.glob(PHONE + "/app/src/main/java/**/*.java", recursive=True)) + \
           sorted(glob.glob(TV + "/app/src/main/java/**/*.java", recursive=True))


def strip_comments_and_strings(s):
    """W8：静态检查先剔除注释与字符串字面量，否则 JSON 字面量里的 { 与 ' 会造成假阳性。"""
    out = list(s)
    i, n = 0, len(s)
    while i < n:
        if s[i:i + 2] == "//":
            while i < n and s[i] != "\n":
                out[i] = " "
                i += 1
        elif s[i:i + 2] == "/*":
            while i < n and s[i:i + 2] != "*/":
                out[i] = " "
                i += 1
            if i < n:
                out[i] = out[i + 1] = " "
                i += 2
        elif s[i] == '"':
            q = '"'
            out[i] = " "
            i += 1
            while i < n:
                if s[i] == "\\":
                    out[i] = " "
                    if i + 1 < n:
                        out[i + 1] = " "
                    i += 2
                    continue
                if s[i] == q:
                    out[i] = " "
                    i += 1
                    break
                if s[i] == "\n":  # 真正的字符字面量跨行：保留换行供后续检测
                    i += 1
                    break
                out[i] = " "
                i += 1
        else:
            i += 1
    return "".join(out)


def code_only(s):
    """去注释/字符串后判定真实代码，避免把说明性文字当成残留（W8）。"""
    return strip_comments_and_strings(s)


def syntax_gate():
    import javalang
    files = java_files()
    ok = True
    for f in files:
        s = open(f, encoding="utf-8").read()
        try:
            javalang.parse.parse(s)
        except Exception as e:
            print("  FAIL  语法 %s: %s" % (os.path.basename(f), e))
            ok = False
        clean = strip_comments_and_strings(s)
        # 字符字面量跨行（CI 曾因 replace('\n',' ') 被脚本转义成真实换行而编译失败）
        # 按字符字面量配对扫描：'\\n' 这种合法的转义不算跨行，只有未闭合的 ' 才算。
        i = 0
        while i < len(clean):
            if clean[i] != "'":
                i += 1
                continue
            j = i + 1
            closed = False
            while j < len(clean):
                if clean[j] == "\\":
                    j += 2
                    continue
                if clean[j] == "'":
                    closed = True
                    break
                if clean[j] == "\n":
                    break
                j += 1
            if not closed:
                print("  FAIL  字符字面量跨行 %s @%d"
                      % (os.path.basename(f), clean.count("\n", 0, i) + 1))
                ok = False
                break
            i = j + 1
        depth = 0
        i = 0
        s = clean
        while i < len(s) - 1:
            if s[i:i + 2] == "/*":
                depth += 1
                i += 2
                continue
            if s[i:i + 2] == "*/":
                depth -= 1
                i += 2
                continue
            i += 1
        if depth != 0:
            print("  FAIL  注释未闭合 %s" % os.path.basename(f))
            ok = False
        if s.count("{") != s.count("}"):
            print("  FAIL  花括号不平衡 %s" % os.path.basename(f))
            ok = False
    check("Java 语法/AST 解析（%d 个文件）" % len(files), ok)
    return ok


def id_gate():
    for repo in (PHONE, TV):
        ids = set()
        for f in glob.glob(repo + "/app/src/main/res/layout/*.xml") + \
                 glob.glob(repo + "/app/src/main/res/values/*.xml"):
            ids |= set(re.findall(r"@\+id/(\w+)", open(f, encoding="utf-8").read()))
        java = "".join(open(f, encoding="utf-8").read() for f in
                       glob.glob(repo + "/app/src/main/java/**/*.java", recursive=True))
        refs = set(re.findall(r"R\.id\.(\w+)", java))
        check("R.id 引用完整性 " + os.path.basename(repo), not (refs - ids),
              "缺失=%s 未用=%s" % (sorted(refs - ids), sorted(ids - refs)))


def undeclared_gate():
    """粗检方法内 `dm.widthPixels` 这类重构后残留的未声明局部 qualifier。"""
    import javalang
    suspicious = []
    for f in java_files():
        try:
            tree = javalang.parse.parse(open(f, encoding="utf-8").read())
        except Exception:
            continue
        _, fields = None, set()
        for _, node in tree.filter(javalang.tree.FieldDeclaration):
            for d in node.declarators:
                fields.add(d.name)
        for _, m in tree.filter(javalang.tree.MethodDeclaration):
            declared = set(fields)
            for p in m.parameters:
                declared.add(p.name)
            for _, v in m.filter(javalang.tree.VariableDeclaration):
                for d in getattr(v, "declarators", []):
                    declared.add(d.name)
            for _, lam in m.filter(javalang.tree.LambdaExpression):
                for p in getattr(lam, "parameters", []):
                    if isinstance(p, str):
                        declared.add(p)
                    else:
                        declared.add(getattr(p, "name", ""))
            for _, ref in m.filter(javalang.tree.MemberReference):
                q = getattr(ref, "qualifier", "")
                if isinstance(q, str) and q and re.fullmatch(r"[a-z][A-Za-z0-9]{0,12}", q):
                    if q not in declared and q not in ("this", "super", "System", "Math",
                                                       "Build", "Log", "Config", "Protocol",
                                                       "ControlMessage", "ShellDisplay",
                                                       "ShellController", "Privilege",
                                                       "TvUi", "CastService", "Decoder",
                                                       "StandardCharsets", "Thread", "String",
                                                       "Integer", "Boolean", "Byte", "Long",
                                                       "Looper", "Handler", "Base64",
                                                       "a", "b", "c", "d", "e", "f", "i",
                                                       "j", "k", "n", "p", "r", "s", "t", "v"):
                        suspicious.append((os.path.basename(f), q))
    check("疑似未声明局部变量（粗检）", not suspicious, str(sorted(set(suspicious))))


def lint_equivalent_gate():
    """W10：本地门槛要覆盖 CI 的 lintVitalRelease 静态检查，不能等 CI 才报。

    隐藏 API 反射（如 KeyEvent/MotionEvent.setDisplayId）在 targetSdk 35 会被
    BlockedPrivateApi 拦成 fatal；允许的前提是方法上有 @SuppressLint 且写明理由
    （代码实际运行在 shell uid 的 app_process 进程，同 scrcpy server）。
    """
    bad = []
    for f in java_files():
        s = open(f, encoding="utf-8").read()
        for m in re.finditer(r'getDeclaredMethod\("(setDisplayId|[A-Za-z]*[Pp]rivate[A-Za-z]*)"', s):
            ctx = s[max(0, m.start() - 900):m.start()]
            if '@SuppressLint("BlockedPrivateApi")' not in ctx:
                bad.append((os.path.basename(f), m.group(1)))
    check("隐藏 API 反射已标注 lint 抑制（等价 lintVitalRelease）", not bad, str(bad))


def feature_gate():
    """W3/W10：新交付功能必须能在源码里被静态确认存在，不能"改了但没接上"。

    1.7 日志链路：两端日志组件、电视分块回传、手机接收/落盘/导出、协议版本、UI 入口。
    """
    def txt(p):
        return open(p, encoding="utf-8").read() if os.path.exists(p) else ""

    ph, tv = PHONE, TV
    need = {
        "手机 RuntimeLog.java": ph + "/app/src/main/java/com/lancast/phone/RuntimeLog.java",
        "电视 RuntimeLog.java": tv + "/app/src/main/java/com/lancast/tv/RuntimeLog.java",
        "手机 LogExport.java": ph + "/app/src/main/java/com/lancast/phone/LogExport.java",
        "FileProvider 路径": ph + "/app/src/main/res/xml/file_paths.xml",
    }
    for name, p in need.items():
        check(name + " 存在", os.path.exists(p))

    pm = txt(ph + "/app/src/main/AndroidManifest.xml")
    check("manifest 注册 FileProvider", "androidx.core.content.FileProvider" in pm
          and ".fileprovider" in pm)
    lay = txt(ph + "/app/src/main/res/layout/activity_main.xml")
    for rid in ("btn_fetch_logs", "btn_export_logs", "btn_saveas_logs",
                "btn_clear_logs", "tv_log_info"):
        check("布局含 " + rid, 'android:id="@+id/' + rid + '"' in lay)
    svc = txt(ph + "/app/src/main/java/com/lancast/phone/CastService.java")
    svcc = code_only(svc)   # 仅用于"无前台投屏代码残留"判定
    check("手机端接收 log_chunk/log_end", '"log_chunk".equals(cmd)' in svc
          and '"log_end".equals(cmd)' in svc and "ACTION_GET_LOGS" in svc)
    check("手机端有导出合并文本", "二、电视接收端回传日志" in
          txt(ph + "/app/src/main/java/com/lancast/phone/LogExport.java"))
    tcs = txt(tv + "/app/src/main/java/com/lancast/tv/ControlServer.java")
    check("电视端分块 sendLogs", "boolean sendLogs(List<String> chunks)" in tcs
          and '"cmd", "log_chunk"' in tcs and '"cmd", "log_end"' in tcs)
    tsv = txt(tv + "/app/src/main/java/com/lancast/tv/CastService.java")
    check("电视端 get_logs 分支", '"get_logs"' in tsv and "pushLogsToPhone" in tsv)
    tma = txt(tv + "/app/src/main/java/com/lancast/tv/MainActivity.java")
    check("电视端一键回传入口", "oneKeyLogs" in tma and "lastInfoMs" in tma)
    for r in (ph, tv):
        found = glob.glob(r + "/app/src/main/java/**/Protocol.java", recursive=True)
        check("协议 v3 " + os.path.basename(r),
              any("VERSION      = 3" in txt(f) for f in found))
    # 日志组件被真正调用，不是孤文件
    n_phone = sum(txt(ph + "/app/src/main/java/com/lancast/phone/" + f).count("RuntimeLog.")
                  for f in os.listdir(ph + "/app/src/main/java/com/lancast/phone")
                  if f.endswith(".java") and f != "RuntimeLog.java")
    n_tv = sum(txt(tv + "/app/src/main/java/com/lancast/tv/" + f).count("RuntimeLog.")
               for f in os.listdir(tv + "/app/src/main/java/com/lancast/tv")
               if f.endswith(".java") and f != "RuntimeLog.java")
    check("日志埋点覆盖两端（手机>=25 / 电视>=15）", n_phone >= 25 and n_tv >= 15,
          "手机 %d 处 / 电视 %d 处" % (n_phone, n_tv))

    # ---- 1.8：从用户导出的真机日志逐条确诊后落下的硬约束 ----
    check("LinkStatus.java 存在",
          os.path.exists(ph + "/app/src/main/java/com/lancast/phone/LinkStatus.java"))
    for rid in ("tv_link", "btn_link_fix"):
        check("布局含 " + rid, 'android:id="@+id/' + rid + '"' in lay)
    le = txt(ph + "/app/src/main/java/com/lancast/phone/LogExport.java")
    check("六步状态快照落盘并被导出", "LinkStatus.exportBlock" in le
          and svc.count("LinkStatus.mark") >= 6 and "三、链路状态快照" in le)
    check("失败建议可操作", "单应用共享投屏" in svc and "拉取电视日志" in svc)
    check("码流中断分类（刚上屏就断 ≠ 检查 WiFi）",
          "streamBroken(IOException" in svc and "视频写入失败" in svc and "自动" in svc)
    check("协议文案随协商版本", '"控制协议 v" + tvV' in svc)
    ma = code_only(txt(ph + "/app/src/main/java/com/lancast/phone/MainActivity.java"))
    check("2.0 只留后台投屏唯一链路（删净前台/整屏投屏）",
          "Capability" not in ma and "MediaProjection" not in svcc
          and "createScreenCaptureIntent" not in ma and "rb_app" not in ma
          and 'Config.mode' not in ma)
    check("遥控页未投屏有反馈且不刷屏",
          "lastTouchHintAt" in ma and "hintNotCasting" in svc and "setRemoteEnabled" in ma)
    for r, pkg_ in ((ph, "com/lancast/phone"), (tv, "com/lancast/tv")):
        rt = txt(r + "/app/src/main/java/" + pkg_ + "/RuntimeLog.java")
        check("脱敏不再全局误伤 6 位数字 " + os.path.basename(r),
              "(?<![0-9])" not in rt and "配对码|配对" in rt and "replaceAll" in rt)
    check("电视端连上就自动回传（不必找按钮）",
          "void onHelloOk()" in tcs and "autoPushLogs()" in tsv and "autoLogSent" in tsv)
    check("电视端返回键用确认对话框（对齐电视导览规范）",
          "AlertDialog" in tma and "退出后台投屏？" in tma
          and "是，退出" in tma and "lastBackMs" not in tma)
    check("解码器异常也进日志", "视频解码器启动失败" in
          txt(tv + "/app/src/main/java/com/lancast/tv/Decoder.java"))

    # ---- 1.9：决策前查资料 → 对齐实现骨架与官方规范 → 反推产品决策 ----
    check("连接键与状态回显（ConnState + ACTION_CONNECT）",
          os.path.exists(ph + "/app/src/main/java/com/lancast/phone/ConnState.java")
          and "ACTION_CONNECT" in svc and "connectTv()" in ma
          and 'android:id="@+id/btn_connect"' in lay
          and 'android:id="@+id/tv_conn"' in lay)
    check("应用宫格而非一列", 'android:numColumns="4"' in lay
          and os.path.exists(ph + "/app/src/main/res/layout/item_app_grid.xml")
          and "item_app_grid" in txt(ph + "/app/src/main/java/com/lancast/phone/AppAdapter.java"))
    check("手动输入 IP 是一等公民", "manualIpDialog()" in ma
          and 'android:id="@+id/btn_manual_ip"' in lay)
    check("后台虚拟屏每 4 秒续亮", "startKeepAlive" in
          txt(ph + "/app/src/main/java/com/lancast/phone/ShellDisplay.java"))
    check("Android 17 内容模式标志", "F_ALLOWS_CONTENT_MODE_SWITCH" in
          txt(ph + "/app/src/main/java/com/lancast/phone/ShellDisplay.java"))
    check("无 MediaProjection 前台投屏残留", "MediaProjection" not in svcc
          and "MediaProjection" not in code_only(
              txt(ph + "/app/src/main/java/com/lancast/phone/Encoder.java")))
    check("显式状态机（对齐 AsyncProcessor/TerminationListener）",
          os.path.exists(ph + "/app/src/main/java/com/lancast/phone/CastState.java")
          and svc.count("CastState.transition") >= 5)
    check("M3 确定性进度条", 'android:id="@+id/pb_link"' in lay
          and "progressBarStyleHorizontal" in lay and "CastState.progress" in ma)
    check("可操作错误三段（观察/下一步/帮助）",
          all(k in txt(ph + "/app/src/main/java/com/lancast/phone/CastState.java")
              for k in ("观察到：", "下一步：", "需要帮助："))
          and "CastState.exportBlock" in le and "导出全部日志" in svc)
    check("只换下游视频 socket 自动恢复（对齐 resetVideo）",
          "openVideoSocket" in svc and "setSoTimeout" in svc
          and "rebuildVideo" in svc and "reset_decoder" in svc)
    check("电视端解码异常主动请求恢复", "onFatal" in
          txt(tv + "/app/src/main/java/com/lancast/tv/Decoder.java")
          and '"reset_video"' in tsv)
    check("未知命令即协议错（对齐 ControlProtocolException）",
          'RuntimeLog.e("PROTO"' in tsv and 'protocol\\\":true' in tsv
          and 'RuntimeLog.e("PROTO"' in tcs)
    refdir = os.path.join(os.path.dirname(PHONE), "_ref/scrcpy")
    if not os.path.isdir(refdir) or not glob.glob(refdir + "/*.java"):
        refdir = os.path.join(PHONE, "tests/ref/scrcpy")
    check("本地有 scrcpy 真源码可核对",
          os.path.isdir(refdir) and len(glob.glob(refdir + "/*.java")) >= 8)


def harness_gate():
    r = subprocess.run([sys.executable, os.path.join(PHONE, "tests", "chain_sim.py")],
                       capture_output=True, text=True)
    tail = "\n".join(r.stdout.splitlines()[-8:])
    print(tail)
    if r.returncode != 0: print("harness stderr:", r.stderr[-2000:])
    check("端到端链路 harness", r.returncode == 0)


def main():
    print("=" * 72)
    print("推送前本地门槛 · W1–W8 对照")
    print("=" * 72)
    syntax_gate()
    id_gate()
    undeclared_gate()
    lint_equivalent_gate()
    feature_gate()
    harness_gate()
    print("\nW1 验证前移(本地门槛) / W2 一次推送一个完整变更 / W3 门槛清单化 /")
    print("W4 边界用例 / W5 状态可回读 / W6 先确认再动手 / W7 小动作 / W8 失败先查测试台")
    print("=" * 72)
    if FAIL:
        print("未通过：", FAIL)
        return 1
    print("全部通过，可推。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
