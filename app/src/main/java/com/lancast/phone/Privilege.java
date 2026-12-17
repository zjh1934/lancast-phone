package com.lancast.phone;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;
import android.view.Surface;

import moe.shizuku.server.IUserService;
import rikka.shizuku.Shizuku;

/**
 * Shizuku 特权通道，严格按 RikkaApps/Shizuku-API 官方 demo 的 UserService 范式：
 *   Shizuku.UserServiceArgs(ComponentName(...)).version(...).tag(...)
 *   Shizuku.bindUserService(args, ServiceConnection)
 *   AIDL destroy() 里 System.exit(0)
 * 不使用官方已标记废弃、将被移除的 Shizuku.newProcess。
 */
public final class Privilege {
    private Privilege() {}
    private static final String TAG = "LanCast/Priv";
    private static Context app;
    private static volatile IUserService remote;
    private static volatile long bindAt;
    private static ServiceConnection connection;

    public static void init(Context c) {
        app = c.getApplicationContext();
        if (hasPermission()) bind();
    }

    public static boolean available() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    public static boolean hasPermission() {
        try {
            return available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return false; }
    }

    public static void request(int code) {
        try { Shizuku.requestPermission(code); } catch (Throwable t) { Log.w(TAG, "请求授权失败", t); }
    }

    public static boolean channelReady() { return remote != null; }

    public static void ensure() {
        if (hasPermission() && remote == null) bind();
    }

    public static String describe() {
        if (!available()) return "未检测到 Shizuku（后台指定应用投屏需要它）";
        if (!hasPermission()) return "Shizuku 已安装，尚未授权本应用";
        if (remote == null) return "Shizuku 已授权 · 选择后台模式即自动建立通道（首次约几秒）";
        int uid = uid();
        return uid == 2000 ? "Shizuku 就绪 · shell 身份 · 可信后台屏可用"
                : (uid == 0 ? "Shizuku 就绪 · root 身份 · 可信后台屏可用"
                            : "Shizuku 就绪 · UID " + uid + " · 后台屏可用");
    }

    private static synchronized void bind() {
        if (app == null || remote != null) return;
        if (System.currentTimeMillis() - bindAt < 2000) return;
        bindAt = System.currentTimeMillis();
        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(app, CastUserService.class.getName()))
                    .daemon(false).version(1)
                    .processNameSuffix("cast").tag("lancast-cast");
            connection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    remote = IUserService.Stub.asInterface(b);
                    Log.i(TAG, "特权通道已建立，UID=" + uid());
                }
                @Override public void onServiceDisconnected(ComponentName n) { remote = null; }
            };
            Shizuku.bindUserService(args, connection);
        } catch (Throwable t) { Log.w(TAG, "绑定特权服务失败", t); }
    }

    /** 同步等待通道就绪（UserService 冷启动需要几秒） */
    public static IUserService get(long waitMs) {
        if (remote == null) bind();
        long end = System.currentTimeMillis() + waitMs;
        while (remote == null && System.currentTimeMillis() < end) {
            try { Thread.sleep(60); } catch (InterruptedException e) { break; }
        }
        return remote;
    }

    /** 返回命令输出（含 __EXIT__N 退出码）；null 表示无可用特权通道 */
    public static String exec(String cmd) {
        IUserService r = get(6000);
        if (r == null) return null;
        try {
            String out = r.exec(cmd);
            if (out != null && !out.startsWith("ERR:")) return out;
            Log.w(TAG, "特权命令返回：" + out);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "特权调用失败", t);
            remote = null;
            return null;
        }
    }

    /** 在 shell 进程用 scrcpy/Mika 的 flag 组合创建可信虚拟屏，返回 displayId */
    public static int createVirtualDisplay(Surface surface, int w, int h, int dpi) {
        IUserService r = get(6000);
        if (r == null) return -1;
        try { return r.createVirtualDisplay(surface, w, h, dpi); }
        catch (Throwable t) { Log.w(TAG, "shell 建屏失败", t); return -1; }
    }

    /** 常驻 Binder 注入（不新建进程）；-1 通道不可用，-2 该 ROM 不支持定向事件。 */
    public static int injectInput(int displayId, int action, int keycode) {
        IUserService r = get(3000);
        if (r == null) return -1;
        try { return r.injectInput(displayId, action, keycode); }
        catch (Throwable t) { return -1; }
    }

    public static int injectTouch(int displayId, int action, int x, int y) {
        IUserService r = get(3000);
        if (r == null) return -1;
        try { return r.injectTouch(displayId, action, x, y); }
        catch (Throwable t) { return -1; }
    }

    public static void releaseVirtualDisplay() {
        IUserService r = remote;
        if (r != null) try { r.releaseVirtualDisplay(); } catch (Throwable ignored) {}
    }

    public static int uid() {
        IUserService r = remote;
        if (r != null) try { return r.uid(); } catch (Throwable ignored) {}
        return -1;
    }
}
