package com.lancast.phone;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.util.DisplayMetrics;
import android.view.Surface;

/**
 * 后台独立屏封装，优先走 Shizuku UserService 在 shell 身份进程创建「可信虚拟屏」
 * （scrcpy NewDisplayCapture + Mika ShellService 的路线），失败才回退到 App 进程公开屏。
 *
 * 编码器输入 Surface 直接作为虚拟屏输出：目标应用画到这块屏上即被 H.264 编码，
 * 主屏完全不受影响，换台就是往同一块屏重新 am start。
 */
public class VirtualScreen {
    private final DisplayManager dm;
    private VirtualDisplay localVd;
    private int displayId = -1;
    private boolean shellMode;

    public VirtualScreen(Context c) {
        dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
    }

    public int create(Surface surface, int w, int h, int dpi) {
        if (surface == null || !surface.isValid()) return -1;
        // 1) 首选：shell 身份的可信屏，可带 OWN_FOCUS / STEAL_TOP_FOCUS_DISABLED
        int id = Privilege.createVirtualDisplay(surface, w, h, dpi);
        if (id >= 0) {
            shellMode = true;
            displayId = id;
            return id;
        }
        // 2) 回退：App 进程的公开虚拟屏（权限受限，但 OWN_CONTENT_ONLY 仍可用）
        shellMode = false;
        if (dm == null) return -1;
        try {
            VirtualDisplay v = dm.createVirtualDisplay("lancast-vscreen", w, h, dpi,
                    surface, ShellDisplay.flags(false));
            if (v != null && v.getDisplay() != null) {
                localVd = v;
                displayId = v.getDisplay().getDisplayId();
                return displayId;
            }
            if (v != null) v.release();
        } catch (Throwable ignored) {}
        return -1;
    }

    public int id() { return displayId; }
    public boolean isShellMode() { return shellMode; }

    public void release() {
        if (shellMode) Privilege.releaseVirtualDisplay();
        try { if (localVd != null) localVd.release(); } catch (Throwable ignored) {}
        localVd = null; displayId = -1; shellMode = false;
    }

    public static int dpi(Context c) {
        DisplayMetrics m = c.getResources().getDisplayMetrics();
        return m.densityDpi > 0 ? m.densityDpi : 320;
    }
}
