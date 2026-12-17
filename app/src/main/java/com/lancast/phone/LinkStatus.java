package com.lancast.phone;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 连接状态快照：用户要能"一眼知道怎么算连上、卡在哪一步、失败了该点什么"。
 *
 * 之前只有一闪而过的 tvChip 文案和"请先开始投屏"重复广播，切页/回来就丢；
 * 这里把六个阶段的结果落盘，首页状态卡与导出日志共用同一份事实（W5 状态可回读）。
 */
public final class LinkStatus {
    private LinkStatus() {}
    private static final String P = "lancast_link";

    public static final String TV = "tv", CTRL = "ctrl", PAIR = "pair",
            VIDEO = "video", ENCODER = "encoder", CAST = "cast";

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    public static synchronized void reset(Context c) {
        p(c).edit().clear().putLong("at", System.currentTimeMillis()).apply();
    }

    public static synchronized void mark(Context c, String stage, boolean ok, String detail) {
        try {
            JSONObject j = new JSONObject();
            j.put("ok", ok).put("detail", detail == null ? "" : detail)
                    .put("at", System.currentTimeMillis());
            p(c).edit().putString(stage, j.toString()).putLong("at", System.currentTimeMillis()).apply();
        } catch (Exception ignored) {}
    }

    public static synchronized void fail(Context c, String msg, String advice) {
        p(c).edit().putString("result", msg == null ? "" : msg)
                .putString("advice", advice == null ? "" : advice)
                .putLong("castAt", -1).apply();
    }

    public static synchronized void success(Context c) {
        p(c).edit().putString("result", "已连上并正在投屏").putString("advice", "")
                .putLong("castAt", System.currentTimeMillis()).apply();
    }

    public static String[] result(Context c) {
        SharedPreferences s = p(c);
        return new String[]{s.getString("result", ""), s.getString("advice", "")};
    }

    /** 首页状态卡文本：每步一个明确符号，失败原因不会被下一步覆盖。 */
    public static String snapshot(Context c) {
        SharedPreferences s = p(c);
        StringBuilder b = new StringBuilder();
        b.append(line(s, TV, "发现电视"));
        b.append(line(s, CTRL, "控制通道"));
        b.append(line(s, PAIR, "配对校验"));
        b.append(line(s, VIDEO, "视频通道"));
        b.append(line(s, ENCODER, "编码器 / 共享授权"));
        b.append(line(s, CAST, "画面上屏"));
        String r = s.getString("result", "");
        if (!r.isEmpty()) b.append("\n结果：").append(r);
        String ad = s.getString("advice", "");
        if (!ad.isEmpty()) b.append("\n建议：").append(ad);
        return b.toString();
    }

    private static String line(SharedPreferences s, String k, String label) {
        String raw = s.getString(k, "");
        if (raw.isEmpty()) return "○ " + label + " · 未开始\n";
        try {
            JSONObject j = new JSONObject(raw);
            boolean ok = j.optBoolean("ok", false);
            String d = j.optString("detail", "");
            return (ok ? "✓ " : "× ") + label + (d.isEmpty() ? "" : " · " + d) + "\n";
        } catch (Exception e) { return "○ " + label + " · 未开始\n"; }
    }

    /** 导出日志里也要带上，一份文件还原链路。 */
    public static String exportBlock(Context c) {
        return snapshot(c);
    }
}
