package com.lancast.phone;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/**
 * 在 Shizuku UserService（shell / UID 2000）进程里创建可信虚拟屏。
 *
 * 设计来源：
 *  - Genymobile/scrcpy : server/.../video/NewDisplayCapture.java（隐藏 flag 位值、按 SDK 分级、createNewVirtualDisplay）
 *  - wangzan101/Mika   : cap/phone/shell/ShellService.kt displayFlags()、retryWithoutTrust()
 *  - scrcpy FakeContext/Workarounds：app_process 进程里用反射构造 Context 与 DisplayManager
 *
 * 关键点：不能用 getSystemService，那样拿到的 DisplayManager 绑的是系统上下文，
 * 包名与 shell uid 对不上；普通 App 也拿不到 ADD_TRUSTED_DISPLAY。
 */
public final class ShellDisplay {
    private ShellDisplay() {}

    // 与 AOSP android.hardware.display.DisplayManager 内部常量一致（不在 public SDK 中）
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

    private static VirtualDisplay vd;

    /** 照 Mika displayFlags(sdk, trusted) + scrcpy NewDisplayCapture.startNew() 的分级组合 */
    static int flags(boolean trusted) {
        int f = F_PUBLIC | F_PRESENTATION | F_OWN_CONTENT_ONLY
                | F_SUPPORTS_TOUCH | F_ROTATES_WITH_CONTENT | F_DESTROY_CONTENT_ON_REMOVAL;
        if (Build.VERSION.SDK_INT >= 33) {          // Android 13 TIRAMISU
            f |= F_TOUCH_FEEDBACK_DISABLED;
            if (trusted) f |= F_TRUSTED | F_OWN_DISPLAY_GROUP | F_ALWAYS_UNLOCKED;
        }
        // STEAL_TOP_FOCUS_DISABLED 必须同时具备 OWN_FOCUS 与 TRUSTED，否则虚拟屏会抢走主屏顶层焦点
        if (Build.VERSION.SDK_INT >= 34 && trusted) { // Android 14 UPSIDE_DOWN_CAKE
            f |= F_OWN_FOCUS | F_DEVICE_DISPLAY_GROUP | F_STEAL_TOP_FOCUS_DISABLED;
        }
        // 不设 SHOULD_SHOW_SYSTEM_DECORATIONS：三星 One UI 等 ROM 会在虚拟屏渲染破损的 DeX 任务栏
        return f;
    }

    private static DisplayManager displayManager() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        Class<?> dmc = Class.forName("android.hardware.display.DisplayManager");
        Constructor<?> ctor = dmc.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        return (DisplayManager) ctor.newInstance(ctx);
    }

    /** 返回 displayId，失败返回 -1 */
    public static synchronized int create(Surface surface, int w, int h, int dpi) {
        release();
        try {
            DisplayManager dm = displayManager();
            boolean trusted = true;
            while (true) {
                try {
                    VirtualDisplay v = dm.createVirtualDisplay(
                            "lancast-vscreen", w, h, dpi, surface, flags(trusted));
                    if (v == null || v.getDisplay() == null) {
                        if (v != null) v.release();
                        return -1;
                    }
                    vd = v;
                    return v.getDisplay().getDisplayId();
                } catch (Throwable t) {
                    // Mika retryWithoutTrust：只有缺权限时才去掉可信标志重试
                    Throwable cause = unwrap(t);
                    if (trusted && cause instanceof SecurityException) { trusted = false; continue; }
                    return -1;
                }
            }
        } catch (Throwable t) {
            return -1;
        }
    }

    private static Throwable unwrap(Throwable t) {
        while ((t instanceof InvocationTargetException || t.getCause() != null)
                && t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }

    public static synchronized void release() {
        try { if (vd != null) vd.release(); } catch (Throwable ignored) {}
        vd = null;
    }

    public static synchronized int id() {
        try { return vd != null && vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1; }
        catch (Throwable t) { return -1; }
    }
}
