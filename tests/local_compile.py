#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
本地真编译门槛（W1「先建可编译的替身，再写实现」）。

用 ecj（Eclipse Compiler for Java）+ 自建 Android/Shizuku/androidx/org.json stub
把两端全部 Java 源码真的编译成 class；stub 缺口由编译错误驱动收敛，不靠猜。
不依赖 Android SDK、不依赖 Gradle、不依赖网络（除首次取 ecj/android.jar）。

用法: python3 tests/local_compile.py
"""
import glob
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # lancast-phone/
WS = os.path.dirname(ROOT)
TOOLS = os.path.join(WS, "_tools")
BUILD = os.path.join(WS, "_build")
STUBS = os.path.join(BUILD, "stubs_src")
STUB_CLASSES = os.path.join(BUILD, "stub_classes")
ECJ = os.path.join(TOOLS, "ecj.jar")
ANDROID_JAR = os.path.join(TOOLS, "android.jar")
FRAMEWORK_JAR = os.path.join(TOOLS, "android_fw.jar")   # robolectric android-all（贴近真机 API 37）
if os.path.exists(FRAMEWORK_JAR) and os.path.getsize(FRAMEWORK_JAR) > 100000000:
    ANDROID_JAR = FRAMEWORK_JAR

os.makedirs(STUBS, exist_ok=True)
os.makedirs(STUB_CLASSES, exist_ok=True)


def emit(path, text):
    full = os.path.join(STUBS, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    with open(full, "w", encoding="utf-8") as f:
        f.write(text.strip() + "\n")
    return full


def r_class(repo, pkg):
    """从 res/ 抽 @+id、layout、drawable、string、color、xml、mipmap、style 生成 R.java。"""
    res = os.path.join(WS, repo, "app/src/main/res")
    groups = {"id": set(), "layout": set(), "drawable": set(), "mipmap": set(),
              "string": set(), "color": set(), "xml": set(), "style": set(), "array": set()}
    for f in glob.glob(res + "/**/*.xml", recursive=True):
        s = open(f, encoding="utf-8").read()
        for name in re.findall(r"@\+(\w+)/(\w+)", s):
            if name[0] in groups:
                groups[name[0]].add(name[1])
        # <string name=..> / <color name=..> / <style name=..>
        base = os.path.basename(os.path.dirname(f)).split("-")[0]
        if base in ("values",):
            for m in re.finditer(r'<(string|color|style|string-array|integer-array)\s+name="([\w.]+)"', s):
                key = {"string": "string", "color": "color", "style": "style",
                       "string-array": "array", "integer-array": "array"}[m.group(1)]
                groups[key].add(m.group(2).replace(".", "_"))
    # 文件型资源（drawable/mipmap/xml/layout）
    for kind in ("drawable", "mipmap", "xml", "layout"):
        for f in glob.glob(os.path.join(res, kind + "*", "*")):
            if os.path.isfile(f):
                groups[kind].add(os.path.splitext(os.path.basename(f))[0])
    out = ["package %s;" % pkg, "public final class R {"]
    for g in ("id", "layout", "drawable", "mipmap", "string", "color", "xml", "style", "array"):
        out.append("  public static final class %s {" % g)
        for n in sorted(groups[g]):
            out.append("    public static final int %s = 0x7f000000 + %d;" % (n, abs(hash(n)) % 100000))
        out.append("  }")
    out.append("}")
    emit("gen/%s/R.java" % pkg.replace(".", "/"), "\n".join(out))


def ecj(args):
    cmd = ["java", "-jar", ECJ, "--release", "11", "-proc:none",
           "-nowarn", "-encoding", "UTF-8"] + args
    p = subprocess.run(cmd, capture_output=True, text=True)
    return p.returncode, p.stdout + p.stderr


def compile_stubs():
    files = glob.glob(STUBS + "/**/*.java", recursive=True)
    code, out = ecj(["-cp", ANDROID_JAR, "-d", STUB_CLASSES] + files)
    if code != 0:
        print("STUB 编译失败:\n" + out[:8000])
        sys.exit(2)
    return len(files)


def compile_app(repo, pkg):
    src = os.path.join(WS, repo, "app/src/main/java")
    out = os.path.join(BUILD, repo)
    os.makedirs(out, exist_ok=True)
    files = glob.glob(src + "/**/*.java", recursive=True)
    files += [os.path.join(STUBS, "gen", pkg.replace(".", "/"), "R.java")]
    code, log = ecj(["-cp", STUB_CLASSES + os.pathsep + ANDROID_JAR, "-d", out] + files)
    errs = [l for l in log.splitlines() if "ERROR in" in l or "error:" in l.lower()]
    return code, log, len(files), errs


def main():
    if not os.path.exists(ECJ) or os.path.getsize(ECJ) < 1000000:
        print("缺少 ecj 编译器: " + ECJ)
        return 3
    import stubs_gen
    stubs_gen.generate(emit, r_class, WS, minimal=(ANDROID_JAR == FRAMEWORK_JAR))
    # AIDL 生成类的可编译替身（Shizuku UserService 的 Binder 接口）
    emit("gen/com/lancast/phone/IRelayCallback.java", """package com.lancast.phone;
public interface IRelayCallback extends android.os.IInterface {
    void onState(int state, String message);
    public static abstract class Stub extends android.os.Binder implements IRelayCallback {
        public static IRelayCallback asInterface(android.os.IBinder b){return null;}
        public android.os.IBinder asBinder(){return null;}
        public abstract void onState(int state, String message);
    }
}""")
    emit("gen/com/lancast/phone/IRelayService.java", """package com.lancast.phone;
public interface IRelayService extends android.os.IInterface {
    void destroy() throws android.os.RemoteException;
    void setCallback(IRelayCallback cb) throws android.os.RemoteException;
    void startCast(String h,int p,String pin,String apk,String pkg,String label,
        int w,int h2,int dpi,int bit,int fps,int audio,boolean force) throws android.os.RemoteException;
    void switchApp(String pkg,String label,boolean force) throws android.os.RemoteException;
    void stopCast() throws android.os.RemoteException;
    void touch(int a,float u,float v) throws android.os.RemoteException;
    void key(int a,int k,int r) throws android.os.RemoteException;
    void pasteText(String t) throws android.os.RemoteException;
    void requestKeyframe() throws android.os.RemoteException;
    int getPreviewPort() throws android.os.RemoteException;
    String getPreviewToken() throws android.os.RemoteException;
    String getLog() throws android.os.RemoteException;
    int getState() throws android.os.RemoteException;
    public static abstract class Stub extends android.os.Binder implements IRelayService {
        public static IRelayService asInterface(android.os.IBinder b){return null;}
        public android.os.IBinder asBinder(){return null;}
        public abstract void destroy() throws android.os.RemoteException;
        public abstract void setCallback(IRelayCallback cb) throws android.os.RemoteException;
        public abstract void startCast(String h,int p,String pin,String apk,String pkg,String label,
            int w,int h2,int dpi,int bit,int fps,int audio,boolean force) throws android.os.RemoteException;
        public abstract void switchApp(String pkg,String label,boolean force) throws android.os.RemoteException;
        public abstract void stopCast() throws android.os.RemoteException;
        public abstract void touch(int a,float u,float v) throws android.os.RemoteException;
        public abstract void key(int a,int k,int r) throws android.os.RemoteException;
        public abstract void pasteText(String t) throws android.os.RemoteException;
        public abstract void requestKeyframe() throws android.os.RemoteException;
        public abstract int getPreviewPort() throws android.os.RemoteException;
        public abstract String getPreviewToken() throws android.os.RemoteException;
        public abstract String getLog() throws android.os.RemoteException;
        public abstract int getState() throws android.os.RemoteException;
    }
}""")
    emit("gen/com/lancast/phone/BuildConfig.java", """package com.lancast.phone;
public final class BuildConfig { public static final int VERSION_CODE = 12; }""")
    print("framework: %s" % os.path.basename(ANDROID_JAR))
    n = compile_stubs()
    print("stub 源文件 %d 个 → 编译通过" % n)
    bad = []
    for repo, pkg in (("lancast-phone", "com.lancast.phone"),
                      ("lancast-tv", "com.lancast.tv")):
        code, log, total, errs = compile_app(repo, pkg)
        status = "通过" if code == 0 else "失败（%d 条错误）" % len(errs)
        print("%s: %d 个源文件 → 真编译 %s" % (repo, total, status))
        if code != 0:
            bad.append((repo, log))
    for repo, log in bad:
        print("\n===== %s 编译错误 =====" % repo)
        print(log[:20000])
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
