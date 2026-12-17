package com.lancast.phone;

import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 在 Shizuku UserService（shell / UID 2000）进程里创建可信虚拟屏。
 *
 * 设计来源（1.4 重写）：
 *  - Genymobile/scrcpy : FakeContext.java / wrappers/DisplayManager.java
 *      app_process 没有 Context；必须用报 com.android.shell 包名的 FakeContext 构造
 *      DisplayManager，否则 DisplayManagerGlobal 上报的包名与 shell uid 不匹配，
 *      createVirtualDisplay 直接 SecurityException: packageName must match the calling uid。
 *  - GitHub「Displays」「Agent screen 建不出来」两份实现笔记：
 *      第二块屏必须手动 requestDisplayPower(displayId, STATE_ON)，否则 state=OFF、
 *      Surface 上没有内容，画面全黑。
 *  - scrcpy NewDisplayCapture / Mika ShellService：隐藏 flag 位值与按 SDK 分级。
 *
 * 1.x 用 ActivityThread.systemMain().getSystemContext()（包名 android，uid 1000），
 * 在 uid 2000 的 UserService 里必然被 packageName 校验拒绝 —— 这是后台屏链路的根因。
 */
public final class ShellDisplay {
    private ShellDisplay() {}

    public static final String SHELL_PACKAGE = "com.android.shell";

    private static final int F_PUBLIC = 1 << 0;
    private static final int F_PRESENTATION = 1 << 1;
    private static final int F_OWN_CONTENT_ONLY = 1 << 3;
    private static final int F_SUPPORTS_TOUCH = 1 << 6;
    private static final int F_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int F_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int F_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    private static final int F_TRUSTED = 1 << 10;
    private static final int F_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int F_ALWAYS_UNLOCKED = 1 << 12;
    private static final int F_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int F_OWN_FOCUS = 1 << 14;
    private static final int F_DEVICE_DISPLAY_GROUP = 1 << 15;
    private static final int F_STEAL_TOP_FOCUS_DISABLED = 1 << 16;
    // scrcpy #7055：Android 17 的桌面模式要求显示可在"镜像/托管任务"间切换。
    private static final int F_ALLOWS_CONTENT_MODE_SWITCH = 1 << 17;

    private static VirtualDisplay vd;
    private static String lastError = "";
    private static volatile boolean keeping;
    private static Thread keeper;

    /** scrcpy FakeContext：只改包名，其余委托给 systemContext。 */
    static final class FakeContext extends ContextWrapper {
        FakeContext(Context base) { super(base); }
        @Override public String getPackageName() { return SHELL_PACKAGE; }
        @Override public String getOpPackageName() { return SHELL_PACKAGE; }
        @Override public Context getApplicationContext() { return this; }
    }

    static int flags(boolean trusted) {
        int f = F_PUBLIC | F_PRESENTATION | F_OWN_CONTENT_ONLY
                | F_SUPPORTS_TOUCH | F_ROTATES_WITH_CONTENT | F_DESTROY_CONTENT_ON_REMOVAL;
        if (Build.VERSION.SDK_INT >= 33) {
            f |= F_TOUCH_FEEDBACK_DISABLED;
            if (trusted) f |= F_TRUSTED | F_OWN_DISPLAY_GROUP | F_ALWAYS_UNLOCKED;
        }
        if (Build.VERSION.SDK_INT >= 34 && trusted) {
            f |= F_OWN_FOCUS | F_DEVICE_DISPLAY_GROUP | F_STEAL_TOP_FOCUS_DISABLED;
        }
        if (Build.VERSION.SDK_INT >= 37) f |= F_ALLOWS_CONTENT_MODE_SWITCH;
        return f;
    }

    private static DisplayManager displayManager() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        Context fake = new FakeContext(sys);
        Constructor<?> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        return (DisplayManager) ctor.newInstance(fake);
    }

    // DisplayManagerGlobal.requestDisplayPower(displayId, 2 = STATE_ON)
    private static void powerOn(int displayId) {
        try {
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object inst = g.getMethod("getInstance").invoke(null);
            Method m = g.getMethod("requestDisplayPower", int.class, int.class);
            m.invoke(inst, displayId, 2);
        } catch (Throwable t) {
            lastError = "点亮虚拟屏失败(可忽略): " + t;
        }
    }

    /** 返回 displayId，失败返回 -1；lastError 供链路自检回读。 */
    public static synchronized int create(Surface surface, int w, int h, int dpi) {
        release();
        lastError = "";
        try {
            DisplayManager dm = displayManager();
            boolean trusted = true;
            while (true) {
                try {
                    VirtualDisplay v = dm.createVirtualDisplay(
                            "lancast-vscreen", w, h, dpi, surface, flags(trusted));
                    if (v == null || v.getDisplay() == null) {
                        if (v != null) v.release();
                        lastError = "createVirtualDisplay 返回空";
                        return -1;
                    }
                    vd = v;
                    int id = v.getDisplay().getDisplayId();
                    powerOn(id);
                    startKeepAlive(id);
                    if (!trusted) lastError = "TRUSTED 被拒，已降级为不可信屏（无法在其上启动普通应用）";
                    return id;
                } catch (Throwable t) {
                    Throwable cause = unwrap(t);
                    if (trusted && (cause instanceof SecurityException)) {
                        lastError = "TRUSTED 权限被拒：" + cause.getMessage();
                        trusted = false;
                        continue;
                    }
                    lastError = "建屏异常：" + cause;
                    return -1;
                }
            }
        } catch (Throwable t) {
            lastError = "构造 shell DisplayManager 失败：" + unwrap(t);
            return -1;
        }
    }

    public static synchronized String lastError() { return lastError; }

    public static synchronized boolean trusted() {
        return vd != null && Build.VERSION.SDK_INT >= 33
                && (lastError == null || !lastError.contains("TRUSTED 被拒，已降级"));
    }

    private static Throwable unwrap(Throwable t) {
        while ((t instanceof InvocationTargetException || t.getCause() != null)
                && t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }

    /**
     * Mika 手机版 / agent-vscreen 的关键细节：虚拟屏会被系统判为 OFF 而黑屏，
     * 必须每 4 秒重新 requestDisplayPower(STATE_ON) 续亮一次，否则后台投屏看着"断了"。
     */
    private static void startKeepAlive(final int displayId) {
        stopKeepAlive();
        keeping = true;
        keeper = new Thread(() -> {
            while (keeping) {
                try { Thread.sleep(4000); } catch (InterruptedException e) { break; }
                if (!keeping) break;
                powerOn(displayId);
            }
        }, "lancast-vd-keepalive");
        keeper.setDaemon(true);
        keeper.start();
    }

    private static void stopKeepAlive() {
        keeping = false;
        Thread t = keeper;
        keeper = null;
        if (t != null) t.interrupt();
    }

    public static synchronized void release() {
        stopKeepAlive();
        try { if (vd != null) vd.release(); } catch (Throwable ignored) {}
        vd = null;
    }

    public static synchronized int id() {
        try { return vd != null && vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1; }
        catch (Throwable t) { return -1; }
    }
}
