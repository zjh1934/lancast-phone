package com.lancast.phone;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import moe.shizuku.server.IUserService;
import rikka.shizuku.Shizuku;

/** Shizuku 特权通道：优先 UserService（官方推荐），失败再退回 newProcess 反射。 */
public final class Privilege {
    private Privilege() {}
    private static final String TAG = "LanCast/Priv";
    private static Context app;
    private static volatile IUserService remote;
    private static volatile long bindAt;
    private static final ExecutorService POOL = Executors.newCachedThreadPool();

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

    /** 授权后主动重试绑定，避免 UserService 冷启动慢导致一直停在「未就绪」 */
    public static void ensure() {
        if (hasPermission() && remote == null) bind();
    }

    public static String describe() {
        if (!available()) return "未检测到 Shizuku（后台指定应用投屏需要它）";
        if (!hasPermission()) return "Shizuku 已安装，尚未授权本应用";
        return remote != null ? "Shizuku 已就绪 · 后台独立屏可用"
                : "Shizuku 已授权 · 选【指定应用后台投屏】即自动建立通道（首次约几秒）";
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
            Shizuku.bindUserService(args, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    remote = IUserService.Stub.asInterface(b);
                    Log.i(TAG, "特权通道已建立");
                }
                @Override public void onServiceDisconnected(ComponentName n) { remote = null; }
            });
        } catch (Throwable t) { Log.w(TAG, "绑定特权服务失败", t); }
    }

    /** 返回命令输出；null 表示完全没有可用特权通道 */
    public static String exec(String cmd) {
        if (!hasPermission()) { bind(); }
        if (remote == null) {
            bind();
            long until = System.currentTimeMillis() + 6000;
            while (remote == null && System.currentTimeMillis() < until) {
                try { Thread.sleep(60); } catch (InterruptedException e) { break; }
            }
        }
        IUserService r = remote;
        if (r != null) {
            try {
                String out = r.exec(cmd);
                if (out != null && !out.startsWith("ERR:")) return out;
                Log.w(TAG, "特权命令返回：" + out);
            } catch (Throwable t) { Log.w(TAG, "特权调用失败", t); }
        }
        return execLegacy(cmd);
    }

    private static String execLegacy(String cmd) {
        Callable<String> task = () -> {
            try {
                Class<?> c = Class.forName("rikka.shizuku.Shizuku");
                Method m = c.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
                m.setAccessible(true);
                Object p = m.invoke(null, new Object[]{new String[]{"sh", "-c", cmd}, null, null});
                InputStream in = (InputStream) p.getClass().getMethod("getInputStream").invoke(p);
                StringBuilder sb = new StringBuilder();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                return sb.toString();
            } catch (Throwable t) { return null; }
        };
        Future<String> f = POOL.submit(task);
        try { return f.get(8, TimeUnit.SECONDS); }
        catch (Exception e) { f.cancel(true); return null; }
    }
}
