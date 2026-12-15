package com.lancast.phone;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.util.DisplayMetrics;
import android.view.Surface;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * 后台独立屏：把目标应用渲染到我们自己创建的 VirtualDisplay 上，
 * 编码器的输入 Surface 直接就是这块屏的输出 —— 主屏完全不受影响，可以照常刷手机。
 * 隐藏 flag 按系统版本逐级降级，能拿到多少用多少。
 */
public class VirtualScreen {
    private final DisplayManager dm;
    private VirtualDisplay vd;
    private int displayId = -1;

    private static final String[] HIDDEN = {
            "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH",
            "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS",
            "VIRTUAL_DISPLAY_FLAG_TRUSTED",
            "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED",
            "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP",
            "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED",
            "VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT",
            "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL"
    };

    public VirtualScreen(Context c) {
        dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
    }

    private static int hidden(String name) {
        try {
            Field f = DisplayManager.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable t) { return 0; }
    }

    public int create(Surface surface, int w, int h, int dpi) {
        if (dm == null) return -1;
        int base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
        int[] each = new int[HIDDEN.length];
        int all = 0;
        for (int i = 0; i < HIDDEN.length; i++) { each[i] = hidden(HIDDEN[i]); all |= each[i]; }

        List<Integer> tries = new ArrayList<>();
        tries.add(base | all);
        for (int e : each) if (e != 0) tries.add(base | (all & ~e));
        tries.add(base);

        for (int flags : tries) {
            try {
                VirtualDisplay v = dm.createVirtualDisplay("lancast-vscreen", w, h, dpi, surface, flags);
                if (v != null && v.getDisplay() != null) {
                    vd = v;
                    displayId = v.getDisplay().getDisplayId();
                    return displayId;
                }
                if (v != null) v.release();
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    public int id() { return displayId; }

    public void release() {
        try { if (vd != null) vd.release(); } catch (Throwable ignored) {}
        vd = null; displayId = -1;
    }

    public static int dpi(Context c) {
        DisplayMetrics m = c.getResources().getDisplayMetrics();
        return m.densityDpi > 0 ? m.densityDpi : 320;
    }
}
