package com.lancast.phone;

import android.content.Context;
import android.content.SharedPreferences;

/** 设置与配对信息（SharedPreferences）。 */
final class Prefs {
    private Prefs() {
    }

    /** 宽, 高, dpi, 码率(bps), 帧率。dpi 取 高度×0.4，让应用按"横屏手机"布局，字不会太小。 */
    static final int[][] QUALITY = {
            {1280, 720, 288, 3000000, 30},
            {1280, 720, 288, 6000000, 30},
            {1920, 1080, 432, 10000000, 30},
            {1920, 1080, 432, 16000000, 60},
    };
    static final String[] QUALITY_NAMES = {
            "流畅 · 720p 30帧 · 3Mbps",
            "标准 · 720p 30帧 · 6Mbps",
            "高清 · 1080p 30帧 · 10Mbps",
            "超清 · 1080p 60帧 · 16Mbps",
    };
    static final String[] AUDIO_NAMES = {
            "电视和手机同时出声（推荐，来电铃声不受影响）",
            "只在电视出声（手机整机静音，包括来电铃声）",
            "不传声音",
    };

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("lancast", Context.MODE_PRIVATE);
    }

    static int quality(Context c) {
        int q = sp(c).getInt("quality", 1);
        return q < 0 || q >= QUALITY.length ? 1 : q;
    }

    static void setQuality(Context c, int q) {
        sp(c).edit().putInt("quality", q).apply();
    }

    static int audio(Context c) {
        int a = sp(c).getInt("audio", 0);
        return a < 0 || a > 2 ? 0 : a;
    }

    static void setAudio(Context c, int a) {
        sp(c).edit().putInt("audio", a).apply();
    }

    static boolean restart(Context c) {
        return sp(c).getBoolean("restart", true);
    }

    static void setRestart(Context c, boolean v) {
        sp(c).edit().putBoolean("restart", v).apply();
    }

    static String pin(Context c, String host) {
        return sp(c).getString("pin_" + host, "");
    }

    static void setPin(Context c, String host, String pin) {
        sp(c).edit().putString("pin_" + host, pin).apply();
    }

    static String lastHost(Context c) {
        return sp(c).getString("last_host", null);
    }

    static String lastName(Context c) {
        return sp(c).getString("last_name", "电视");
    }

    static int lastPort(Context c) {
        return sp(c).getInt("last_port", Proto.TV_PORT);
    }

    static void setLast(Context c, String host, String name, int port) {
        sp(c).edit().putString("last_host", host).putString("last_name", name).putInt("last_port", port).apply();
    }

    static boolean permAsked(Context c) {
        return sp(c).getBoolean("perm_asked", false);
    }

    static void setPermAsked(Context c) {
        sp(c).edit().putBoolean("perm_asked", true).apply();
    }
}
