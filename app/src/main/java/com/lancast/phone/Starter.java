package com.lancast.phone;

import android.content.Context;
import android.content.Intent;

/** 统一的「启动投屏」Intent 构造器：界面、快捷磁贴、通知栏走同一套参数。 */
public final class Starter {
    private Starter() {}

    public static final String[] RES_LABEL = {"1280×720 · 推荐", "1920×1080 · 高清", "960×540 · 省电", "854×480 · 最省"};
    public static final int[][] RES_WH = {{1280, 720}, {1920, 1080}, {960, 540}, {854, 480}};
    public static final int[] FPS = {30, 24, 60};
    public static final String[] FPS_LABEL = {"30 帧", "24 帧", "60 帧"};
    public static final int[] BIT = {4000000, 2000000, 6000000, 8000000, 1500000};
    public static final String[] BIT_LABEL = {"4 Mbps · 推荐", "2 Mbps", "6 Mbps", "8 Mbps", "1.5 Mbps · 省流"};

    public static Intent build(Context c, String host, String code, String mode,
                               String pkg, String label, String component,
                               boolean audio, Intent projectionData) {
        int ri = clamp(Config.resIndex(c), RES_WH.length);
        int fi = clamp(Config.fpsIndex(c), FPS.length);
        int bi = clamp(Config.bitIndex(c), BIT.length);
        Intent i = new Intent(c, CastService.class).setAction(CastService.ACTION_START);
        i.putExtra("host", host).putExtra("code", code).putExtra("mode", mode)
                .putExtra("pkg", pkg).putExtra("label", label).putExtra("component", component)
                .putExtra("w", RES_WH[ri][0]).putExtra("h", RES_WH[ri][1])
                .putExtra("fps", FPS[fi]).putExtra("bit", BIT[bi])
                .putExtra("dpi", VirtualScreen.dpi(c))
                .putExtra("audio", audio);
        if (projectionData != null) i.putExtra("projection_data", projectionData);
        return i;
    }

    public static Intent switchTo(Context c, String pkg, String label, String component) {
        return new Intent(c, CastService.class).setAction(CastService.ACTION_SWITCH)
                .putExtra("pkg", pkg).putExtra("label", label).putExtra("component", component);
    }

    private static int clamp(int v, int max) { return Math.max(0, Math.min(v, max - 1)); }
}
