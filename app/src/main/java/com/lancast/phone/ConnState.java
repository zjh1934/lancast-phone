package com.lancast.phone;

import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

/**
 * 「连没连上电视」的单一事实源。
 *
 * 2.0 之前：控制通道只在"开始投屏"里做 hello 配对，投屏前没有任何地方回答
 * "已连接还是没连接"，首页也没有连接动作；发现只是悄悄把 IP 填进设置页输入框。
 * 用户指出的是对的——缺的是连接键与状态回显，不是"检测不到"。
 *
 * 另外一条真因：电视端 ControlServer 每 accept 一个新 socket 就 dropPhone() 踢掉旧的，
 * 所以"连接"与"投屏"绝不能各开一条 ControlClient。这里只记录状态、发广播，
 * 连接动作本身统一由 CastService.ACTION_CONNECT 持有一条 control 完成（单一归属）。
 */
public final class ConnState {
    private ConnState() {}

    public static final String ACTION = "com.lancast.phone.CONN_STATE";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_DETAIL = "detail";

    public static final int NONE = 0;        // 未连接
    public static final int CONNECTING = 1;  // 连接中
    public static final int CONNECTED = 2;   // 已连接（hello 配对成功）
    public static final int FAILED = 3;      // 失败（带原因）

    public static String label(int s) {
        switch (s) {
            case CONNECTING: return "连接中";
            case CONNECTED:  return "已连接";
            case FAILED:     return "连接失败";
            default:         return "未连接";
        }
    }

    public static int dot(int s) {
        switch (s) {
            case CONNECTING: return 0xFFB4A0FF; // 紫：进行中
            case CONNECTED:  return 0xFF3EE0A0; // 绿：已连接
            case FAILED:     return 0xFFFF6B6B; // 红：失败
            default:         return 0xFF6B7A90; // 灰：未连接
        }
    }

    private static volatile int state = NONE;
    private static volatile String detail = "";
    private static volatile String host = "";
    private static volatile String tv = "";

    public static int get() { return state; }
    public static String detail() { return detail; }
    public static String host() { return host; }
    public static String tv() { return tv; }

    /** 唯一写入口：落盘 + 广播，切页、重开 App 后首页仍读到同一份事实。 */
    public static synchronized void set(Context c, int s, String d, String h, String name) {
        state = s;
        detail = d == null ? "" : d;
        host = h == null ? "" : h;
        tv = name == null ? "" : name;
        RuntimeLog.event("CONN", label(s) + " | " + detail
                + (host.isEmpty() ? "" : " | " + host)
                + (tv.isEmpty() ? "" : " | " + tv));
        try {
            JSONObject j = new JSONObject().put("state", s).put("detail", detail)
                    .put("host", host).put("tv", tv).put("at", System.currentTimeMillis());
            c.getSharedPreferences("lancast_conn", Context.MODE_PRIVATE)
                    .edit().putString("conn", j.toString()).apply();
        } catch (Exception ignored) {}
        try {
            c.sendBroadcast(new Intent(ACTION)
                    .putExtra(EXTRA_STATE, s).putExtra(EXTRA_DETAIL, detail)
                    .setPackage(c.getPackageName()));
        } catch (Exception ignored) {}
    }

    /** 进程重启后从磁盘恢复（控制通道已断，故只恢复文案，不谎报已连接）。 */
    public static synchronized void restore(Context c) {
        try {
            String raw = c.getSharedPreferences("lancast_conn", Context.MODE_PRIVATE)
                    .getString("conn", "");
            if (raw == null || raw.isEmpty()) return;
            JSONObject j = new JSONObject(raw);
            host = j.optString("host", "");
            tv = j.optString("tv", "");
            int s = j.optInt("state", NONE);
            if (s == CONNECTED) {
                state = NONE;
                detail = "上次已连接 " + (tv.isEmpty() ? host : tv) + "，重开后需重新连接";
            } else if (s == FAILED) {
                state = FAILED; detail = j.optString("detail", "");
            } else {
                state = NONE; detail = "未连接电视";
            }
        } catch (Exception ignored) {}
    }

    public static String summary() {
        switch (state) {
            case CONNECTED:  return "已连接 · " + (tv.isEmpty() ? host : tv + "  " + host);
            case CONNECTING: return "连接中 · " + (host.isEmpty() ? "正在握手" : host);
            case FAILED:     return "连接失败 · " + detail;
            default:         return detail.isEmpty() ? "未连接电视" : detail;
        }
    }
}
