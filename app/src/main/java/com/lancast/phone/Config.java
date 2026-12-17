package com.lancast.phone;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class Config {
    private Config() {}
    private static final String P = "lancast_phone";
    static SharedPreferences p(Context c) { return c.getSharedPreferences(P, Context.MODE_PRIVATE); }

    public static String lastHost(Context c) { return p(c).getString("host", ""); }
    public static String lastCode(Context c) { return p(c).getString("code", ""); }
    public static String lastTv(Context c) { return p(c).getString("tv", ""); }
    public static void saveTv(Context c, String name, String ip, String code) {
        p(c).edit().putString("tv", name).putString("host", ip).putString("code", code).apply();
    }

    public static int resIndex(Context c) { return p(c).getInt("res", 0); }
    public static int fpsIndex(Context c) { return p(c).getInt("fps", 0); }
    public static int bitIndex(Context c) { return p(c).getInt("bit", 0); }
    public static boolean audio(Context c) { return p(c).getBoolean("audio", false); }
    public static String mode(Context c) { return p(c).getString("mode", "share"); }
    public static void saveSettings(Context c, int res, int fps, int bit, boolean audio, String mode) {
        p(c).edit().putInt("res", res).putInt("fps", fps).putInt("bit", bit)
                .putBoolean("audio", audio).putString("mode", mode).apply();
    }

    /** 最后一次链路状态与步骤：Activity 切走再回来时恢复，不依赖广播接收器生命周期。 */
    public static void setStatus(Context c, String state, String detail, boolean casting) {
        p(c).edit().putString("last_state", state).putString("last_detail", detail)
                .putBoolean("last_casting", casting).apply();
    }
    public static String lastState(Context c) { return p(c).getString("last_state", "待机"); }
    public static String lastDetail(Context c) { return p(c).getString("last_detail", ""); }
    public static void setStep(Context c, String step) { p(c).edit().putString("last_step", step).apply(); }
    public static String lastStep(Context c) { return p(c).getString("last_step", ""); }

    public static final class Recent {
        public final String pkg, label, component;
        public Recent(String p, String l, String c) { pkg = p; label = l; component = c; }
    }

    public static List<Recent> recent(Context c) {
        List<Recent> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(p(c).getString("recent", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new Recent(o.optString("pkg"), o.optString("label"), o.optString("component")));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static void pushRecent(Context c, String pkg, String label, String component) {
        if (pkg == null || pkg.isEmpty()) return;
        List<Recent> old = recent(c);
        JSONArray a = new JSONArray();
        try {
            JSONObject h = new JSONObject();
            h.put("pkg", pkg); h.put("label", label); h.put("component", component);
            a.put(h);
            for (Recent r : old) {
                if (pkg.equals(r.pkg) || a.length() >= 8) continue;
                JSONObject o = new JSONObject();
                o.put("pkg", r.pkg); o.put("label", r.label); o.put("component", r.component);
                a.put(o);
            }
            p(c).edit().putString("recent", a.toString()).apply();
        } catch (Exception ignored) {}
    }
}
