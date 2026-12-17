package com.lancast.phone;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Surface;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 手机端投屏内核。全程前台服务 + 独立线程：手机主屏想干什么就干什么，
 * 通过 ACTION_SWITCH 可以在任意时刻换掉电视上正在播的那个应用。
 */
public class CastService extends Service {
    private static final String TAG = "LanCast/Svc";
    private static final String CH = "lancast_phone";

    public static final String ACTION_START  = "com.lancast.phone.START";
    public static final String ACTION_SWITCH = "com.lancast.phone.SWITCH";
    public static final String ACTION_STOP   = "com.lancast.phone.STOP";
    public static final String ACTION_NEXT   = "com.lancast.phone.NEXT";
    public static final String ACTION_STATUS = "com.lancast.phone.STATUS";
    public static final String ACTION_KEY   = "com.lancast.phone.KEY";
    public static final String ACTION_TOUCH = "com.lancast.phone.TOUCH";
    public static final String ACTION_GET_LOGS = "com.lancast.phone.GET_LOGS";

    private static volatile CastService sInstance;
    public static boolean isCasting() { CastService s = sInstance; return s != null && s.casting; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjectionManager mpm;
    private volatile boolean casting;
    private String host, code, mode, pkg, label, component, tvName;
    private int w = 1280, h = 720, fps = 30, bitrate = 4000000, dpi = 320;
    private boolean audio, needProjection;
    private Intent projectionData;
    private MediaProjection.Callback projectionCb;

    private ControlClient control;
    private Socket videoSocket;
    private OutputStream videoOut;
    private Encoder encoder;
    private VirtualScreen vscreen;
    private VirtualDisplay mirror;
    private MediaProjection projection;
    private Thread starter;

    @Override public void onCreate() {
        super.onCreate();
        RuntimeLog.init(this);
        RuntimeLog.i("SVC", "控制端服务 onCreate");
        sInstance = this;
        mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        makeChannel();
    }

    private void makeChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel c = new NotificationChannel(CH, "幻屏投屏",
                        NotificationManager.IMPORTANCE_LOW);
                c.setDescription("后台投屏控制");
                nm.createNotificationChannel(c);
            }
        }
    }

    private Notification notify(String text) {
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CastService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent next = PendingIntent.getService(this, 2,
                new Intent(this, CastService.class).setAction(ACTION_NEXT),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("幻屏 · 控制端")
                .setContentText(text)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_play, "换一个", next)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
                .build();
    }

    private void startFg(boolean projectionType) {
        Notification n = notify("正在连接电视…");
        int type = projectionType ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                                  : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, type);
        else startForeground(1, n);
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(1, notify(label + " → " + tvName + "（点击换一个/停止）"));
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i == null) return START_NOT_STICKY;
        String a = i.getAction();
        if (ACTION_STOP.equals(a)) { stopCast(true); stopSelf(); return START_NOT_STICKY; }
        if (ACTION_NEXT.equals(a)) { nextApp(); return START_STICKY; }
        if (ACTION_KEY.equals(a)) { injectKey(i.getIntExtra("key", 0)); return START_STICKY; }
        if (ACTION_TOUCH.equals(a)) {
            injectTouch(i.getIntExtra("action", 0),
                    i.getFloatExtra("fx", 0f), i.getFloatExtra("fy", 0f));
            return START_STICKY;
        }
        if (ACTION_GET_LOGS.equals(a)) { requestTvLogs(); return START_STICKY; }
        if (ACTION_SWITCH.equals(a)) {
            doSwitch(i.getStringExtra("pkg"), i.getStringExtra("label"), i.getStringExtra("component"));
            return START_STICKY;
        }
        if (ACTION_START.equals(a)) {
            if (casting) stopCast(false);
            host = i.getStringExtra("host");
            code = i.getStringExtra("code");
            mode = i.getStringExtra("mode");
            pkg = i.getStringExtra("pkg");
            label = i.getStringExtra("label");
            component = i.getStringExtra("component");
            w = i.getIntExtra("w", 1280);
            h = i.getIntExtra("h", 720);
            fps = i.getIntExtra("fps", 30);
            bitrate = i.getIntExtra("bit", 4000000);
            dpi = i.getIntExtra("dpi", 320);
            audio = i.getBooleanExtra("audio", false);
            projectionData = (Intent) i.getParcelableExtra("projection_data");
            // 三种链路：
            //  share  = MediaProjection「共享某个应用」，手机前台照常用（默认，免 Shizuku）
            //  screen = MediaProjection「整个屏幕」
            //  app    = Shizuku/shell 可信虚拟屏 + am start --display，代码内可随时换台
            CastState.reset(this);
            CastState.transition(this, CastState.Phase.CONNECTING, "已发现电视 " + host, "建立控制通道", "导出全部日志");
            LinkStatus.mark(this, LinkStatus.TV, true, host);
            RuntimeLog.event("START", "请求投屏 host=" + host + " mode=" + mode
                    + " pkg=" + pkg + " " + w + "x" + h + "@" + fps + " bit=" + bitrate
                    + " audio=" + audio + " 投影令牌=" + (projectionData != null));
            needProjection = "share".equals(mode) || "screen".equals(mode);
            if (!needProjection) audio = false; // 声音需要投影令牌，app 模式不弹框
            startFg(needProjection);
            starter = new Thread(this::runStart, "lancast-start");
            starter.setDaemon(true);
            starter.start();
        }
        return START_STICKY;
    }

    private final ControlClient.Callback controlCb = new ControlClient.Callback() {
        @Override public void onMessage(JSONObject j) {
            String cmd = j.optString("cmd");
            if ("request_switch".equals(cmd)) {
                String p = j.optString("pkg"), l = j.optString("label");
                doSwitch(p, l, resolveComponent(p));
            } else if ("request_stop".equals(cmd)) {
                main.post(() -> { stopCast(false); stopSelf(); });
            } else if ("request_key".equals(cmd)) {
                injectKey(j.optInt("key", 0));
            } else if ("log_chunk".equals(cmd)) {
                onTvLogChunk(j);
            } else if ("log_end".equals(cmd)) {
                onTvLogEnd(j);
            } else if ("error".equals(cmd) && (tvLogId != null || tvLogPending)) {
                RuntimeLog.w("TVLOG", "电视端回报错误: " + j.optString("msg", ""));
                broadcast("电视日志", "电视端不支持日志回传，请把电视端升到 1.7");
                clearTvLogSession();
            }
        }
        @Override public void onGone() {
            // scrcpy 的连接管理：控制通道断开不等于投屏结束，视频/编码链路还在。
            // 只在仍在投屏时自动重连，不重建视频通道，避免把电视画面打断。
            if (!casting || control == null) return;
            new Thread(() -> {
                for (int i = 0; i < 5 && casting; i++) {
                    try { Thread.sleep(1500); } catch (InterruptedException e) { break; }
                    ControlClient c = control;
                    if (c == null) break;
                    if (c.isConnected()) return;
                    if (c.connect(host, controlCb)) {
                        c.setBinary(Protocol.VERSION >= 2);
                        try {
                            c.send(new JSONObject().put("cmd", "hello").put("code", code)
                                    .put("v", Protocol.VERSION));
                        } catch (Exception ignored) {}
                        report("控制通道已重连");
                        return;
                    }
                }
                if (casting) main.post(() -> fail("控制通道断开且重连失败"));
            }, "lancast-reconnect").start();
        }
    };

    private void runStart() {
        try {
            ControlClient old = control;
            if (old != null) old.close();
            control = new ControlClient();
            if (!control.connect(host, controlCb))
                throw new Exception("连不上电视，检查 IP 和同一 WiFi");
            RuntimeLog.i("CTRL", "控制通道已连接 " + host + ":" + Protocol.CONTROL_PORT);
            CastState.transition(this, CastState.Phase.NEGOTIATING, "控制通道已连上 " + host, "校验配对码与协议版本", "导出全部日志");
            LinkStatus.mark(this, LinkStatus.CTRL, true, host + ":" + Protocol.CONTROL_PORT);
            report("控制通道已连接，正在校验配对码");
            control.send(new JSONObject().put("cmd", "hello").put("code", code)
                    .put("device", Build.MODEL).put("v", Protocol.VERSION));
            JSONObject r = control.waitFor("status", 6000);
            if (r == null || "error".equals(r.optString("cmd")))
                throw new Exception(r == null ? "电视无响应" : r.optString("msg", "配对码不正确"));
            tvName = r.optString("tv", host);
            // 版本协商：电视回 v=2/bin=true 才把后续命令切成 scrcpy 风格二进制控制消息
            boolean bin = r.optInt("v", 1) >= 2 && r.optBoolean("bin", false);
            RuntimeLog.event("PROTO", "协商结果 手机v=" + Protocol.VERSION
                    + " 电视v=" + r.optInt("v", 1) + " bin=" + bin);
            control.setBinary(bin);
            int tvV = r.optInt("v", 1);
            CastState.transition(this, CastState.Phase.STARTING, "协议 v" + tvV + (bin ? " 二进制控制消息" : " JSON 兼容"),
                    "建立视频通道并启动编码器", "导出全部日志");
            LinkStatus.mark(this, LinkStatus.PAIR, true, "v" + tvV + (bin ? " 二进制" : " JSON"));
            report(bin ? "控制协议 v" + tvV + "（二进制控制消息）" : "控制协议 v1（JSON 兼容）");

            control.send(new JSONObject().put("cmd", "start")
                    .put("w", w).put("h", h).put("fps", fps)
                    .put("codec", "avc").put("audio", audio)
                    .put("mode", mode).put("pkg", pkg).put("label", label));
            JSONObject ready = control.waitFor("ready", 6000);
            if (ready == null || !"ready".equals(ready.optString("cmd")))
                throw new Exception("电视未就绪：" + (ready == null ? "无响应" : ready.optString("msg", "未知")) );
            report("电视已就绪，建立视频通道");
            RuntimeLog.event("PROTO", "电视 ready，视频端口 " + ready.optInt("port", Protocol.VIDEO_PORT));

            openVideoSocket();

            Encoder.Sink sink = (t, b, o, l) -> {
                OutputStream os = videoOut;
                if (os == null) return; // 本端已清理，编码器尾巴不算故障
                try { Protocol.writeFrame(os, t, b, o, l); }
                catch (IOException e) { streamBroken(e); }
                catch (Exception e) { RuntimeLog.w("VIDEO", "写帧异常(清理中): " + e); }
            };
            encoder = new Encoder();
            Surface surface = encoder.startVideo(w, h, fps, bitrate, sink);
            report("H.264 编码器已启动");
            LinkStatus.mark(this, LinkStatus.ENCODER, true, w + "x" + h + "@" + fps);

            if (needProjection) {
                if (projectionData == null) throw new Exception("缺少共享授权：请重新点【开始投屏】并在系统框里选择");
                // Android 14+：getMediaProjection 必须在 mediaProjection 类型 FGS 运行期间调用
                projection = mpm.getMediaProjection(Activity.RESULT_OK, projectionData);
                if (projection == null) throw new Exception("系统未授予共享令牌");
                projectionCb = new MediaProjection.Callback() {
                    @Override public void onStop() {
                        main.post(() -> fail("共享已被系统停止（可从快捷设置撤销）"));
                    }
                    // Android 14(API 34) 应用屏幕共享回调：捕获区域变化 / 被别的应用完全遮住时
                    // 系统允许宿主在输出 Surface 上调整或隐藏内容，别继续发无效帧。
                    @Override public void onCapturedContentResize(int width, int height) {
                        main.post(() -> {
                            w = width; h = height;
                            if (encoder != null) encoder.requestSync();
                            broadcast("正在投屏", "共享区域变为 " + width + "×" + height);
                        });
                    }
                    @Override public void onCapturedContentVisibilityChanged(boolean visible) {
                        if (!visible && videoOut != null) {
                            try { Protocol.writeFrame(videoOut, Protocol.T_HEARTBEAT, new byte[0], 0, 0); }
                            catch (IOException ignored) {}
                        }
                    }
                };
                projection.registerCallback(projectionCb, new Handler(Looper.getMainLooper()));
                // 用户在系统框选「共享某个应用」时，这里只捕获那个应用窗口：
                // 系统只把所选应用的内容投到这块 Surface，手机主屏与前台完全不受影响。
                mirror = projection.createVirtualDisplay("lancast-capture", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
                if (mirror == null) throw new Exception("系统共享虚拟屏创建失败");
                report("MediaProjection 共享屏已建立");
                LinkStatus.mark(this, LinkStatus.ENCODER, true, "系统共享授权已获得");
                if (audio) encoder.startAudio(projection, sink);
            } else {
                // Shizuku / shell 可信虚拟屏：代码内可随时 am start --display 换应用
                vscreen = new VirtualScreen(this);
                int id = vscreen.create(surface, w, h, dpi);
                if (id < 0) {
                    String diag = Privilege.exec("__lancast_diag__");
                    throw new Exception("可信后台屏建不起来（" + shortDiag(diag)
                            + "）。可改用默认的【单应用共享投屏】，免 Shizuku");
                }
                if (!vscreen.isShellMode()) {
                    RuntimeLog.e("VSCREEN", "shell 可信虚拟屏不可用，回退成公开屏；"
                            + "系统 API " + Build.VERSION.SDK_INT
                            + " Shizuku=" + Privilege.describe());
                    LinkStatus.mark(this, LinkStatus.CAST, false, "后台虚拟屏不可用");
                    throw new Exception("只拿到不可信公开屏（当前系统不支持后台虚拟屏），请切回【单应用共享投屏】");
                }
                if (component == null || component.isEmpty()) component = resolveComponent(pkg);
                if (component == null) throw new Exception("找不到该应用的启动入口");
                if (!launchOnDisplay(id, pkg, component))
                    throw new Exception("应用未能落到后台屏（am start --display 失败，Android 15 QPR2 可能已收回 shell 权限）");
                report("可信后台屏 + 落点校验通过");
            }

            casting = true;
            CastState.transition(this, CastState.Phase.CASTING, "画面已上屏（" + mode + " / " + label + "）",
                    "", "导出全部日志");
            castReadyAt = System.currentTimeMillis();
            LinkStatus.mark(this, LinkStatus.CAST, true, mode + " / " + label);
            LinkStatus.success(this);
            RuntimeLog.event("CAST", "投屏链路就绪 mode=" + mode + " pkg=" + pkg
                    + " displayId=" + (vscreen == null ? -1 : vscreen.id()));
            startWatchdog();
            Config.pushRecent(this, pkg, label, component);
            Config.saveTv(this, tvName, host, code);
            updateNotification();
            broadcast("正在投屏", label + " → " + tvName);
        } catch (Exception e) {
            Log.w(TAG, "启动投屏失败", e);
            RuntimeLog.e("START", "启动失败: " + android.util.Log.getStackTraceString(e));
            fail(e.getMessage() == null ? "启动失败" : e.getMessage());
        }
    }

    /**
     * 借鉴 Mika / 虚拟副屏实践的 `input -d N keyevent K`：按键只落到后台虚拟屏。
     * KEYCODE_HOME 一律不发 —— 后台屏没有桌面，HOME 会作用到主屏，直接打扰用户（Mika 明确记录的坑）。
     * 失败就明确报错，绝不退回无 -d 的 input（那样会打到主屏）。
     */
    /** 1.7 实测：未投屏时狂点遥控页会刷出几十条一模一样的广播，反而看不清状态。 */
    private long lastHintAt;
    private void hintNotCasting(String where) {
        if (System.currentTimeMillis() - lastHintAt < 1500) return;
        lastHintAt = System.currentTimeMillis();
        broadcast("提示", "请先开始投屏（" + where + " 暂不可用）");
    }

    private void injectKey(int key) {
        if (key <= 0 || key == KeyEvent.KEYCODE_HOME) return;
        if (!casting) { hintNotCasting("按键遥控"); return; }
        if (!"app".equals(mode) || vscreen == null) {
            broadcast("提示", "整屏模式请直接在手机上操作");
            return;
        }
        final int displayId = vscreen.id();
        if (displayId < 0) return;
        new Thread(() -> {
            // 优先常驻 Binder 注入（scrcpy Device.java 的做法，不每条按键新建进程）
            int down = Privilege.injectInput(displayId, KeyEvent.ACTION_DOWN, key);
            if (down == 0) {
                int up = Privilege.injectInput(displayId, KeyEvent.ACTION_UP, key);
                if (up == 0) return;
            }
            String out = Privilege.exec("input -d " + displayId + " keyevent " + key);
            boolean ok = out != null && exitCode(out) == 0;
            if (ok) {
                String low = out.toLowerCase();
                ok = !low.contains("unknown option") && !low.contains("unknown command")
                        && !low.contains("exception") && !low.contains("java.lang.");
            }
            if (!ok) {
                Log.w(TAG, "定向按键注入失败: " + out);
                main.post(() -> broadcast("遥控失败", "此系统不支持 input -d 定向注入"));
            }
        }, "lancast-key").start();
    }

    /**
     * 触摸遥控（T13）：把手机遥控页上的 0~1 相对坐标按视频尺寸映射成设备像素，
     * 对齐 scrcpy `PositionMapper.map()` 的"坐标用视频尺寸"原则；
     * 注入走 ShellController 的常驻 Binder（scrcpy Device.injectTouch），失败才回退
     * `input -d N tap`（慢约两个数量级，只兜底点击）。
     */
    private void injectTouch(int action, float fx, float fy) {
        if (!casting) { hintNotCasting("触摸板"); return; }
        if (!"app".equals(mode) || vscreen == null) {
            broadcast("提示", "触摸遥控仅用于后台虚拟屏方式；单应用共享请直接在手机上操作该应用");
            return;
        }
        final int displayId = vscreen.id();
        if (displayId < 0) return;
        final int x = (int) (Math.max(0f, Math.min(1f, fx)) * w);
        final int y = (int) (Math.max(0f, Math.min(1f, fy)) * h);
        RuntimeLog.d("TOUCH", "注入触摸 action=" + action + " (" + x + "," + y
                + ") display=" + displayId);
        new Thread(() -> {
            int r = Privilege.injectTouch(displayId, action, x, y);
            if (r == 0) return;
            if (action != 0) return; // tap 自带 down+up，只在 DOWN 兜底一次
            String out = Privilege.exec("input -d " + displayId + " tap " + x + " " + y);
            if (out == null || exitCode(out) != 0)
                main.post(() -> broadcast("遥控失败", "此系统不支持定向触摸注入"));
        }, "lancast-touch").start();
    }

    /** 借鉴虚拟副屏实践：先解析 Activity，再看退出码，最后回读任务栈确认真的落在目标屏 */
    private boolean launchOnDisplay(int id, String pkg, String comp) {
        String component = comp;
        if (component == null || component.isEmpty()) {
            String out = Privilege.exec("cmd package resolve-activity --brief " + pkg);
            if (out != null) {
                String[] lines = out.split("\n");
                for (int i = lines.length - 1; i >= 0; i--) {
                    if (lines[i].contains("/")) { component = lines[i].trim(); break; }
                }
            }
        }
        if (component == null || component.isEmpty()) return false;
        // scrcpy Device.startApp 用 FLAG_ACTIVITY_NEW_TASK + ActivityOptions.setLaunchDisplayId；
        // 再加 MULTIPLE_TASK：若用户正好在主屏用同一个 App，系统会把主屏那个 task 挪到虚拟屏，
        // 直接打扰前台（Mika 记录的坑）。强制新建 task 才能守住「手机照常用」。
        String out = Privilege.exec("am start --display " + id + " --windowingMode 1"
                + " --activity-new-task --activity-multiple-task -n " + component);
        if (out == null || exitCode(out) != 0) {
            Log.w(TAG, "am start 失败: " + out);
            // 部分 ROM 不认 --activity-multiple-task，退回 NEW_TASK 再试一次
            out = Privilege.exec("am start --display " + id + " --windowingMode 1"
                    + " --activity-new-task -n " + component);
            if (out == null || exitCode(out) != 0) return false;
        }
        // 命令返回 0 不代表落点对：等 UI 落定，再读任务栈归属
        try { Thread.sleep(900); } catch (InterruptedException ignored) {}
        for (int i = 0; i < 6; i++) {
            if (packageOnDisplay(pkg, id)) return true;
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
        }
        Log.w(TAG, "落点校验未通过，包 " + pkg + " 不在 display " + id);
        return false;
    }

    private static int exitCode(String out) {
        int k = out.indexOf("__EXIT__");
        if (k < 0) return -1;
        int e = out.indexOf('\n', k);
        try { return Integer.parseInt(out.substring(k + 8, e < 0 ? out.length() : e).trim()); }
        catch (Exception ignored) { return -1; }
    }

    /** 照虚拟副屏实践：am stack list 按 RootTask 分块；退路 dumpsys activity activities 按 displayId=N 分段 */
    private boolean packageOnDisplay(String pkg, int displayId) {
        String s = Privilege.exec("am stack list");
        if (s != null) {
            String[] blocks = s.split("(?=(RootTask|Stack) id=)");
            for (String b : blocks) {
                if (b.contains("displayId=" + displayId) && b.contains(pkg + "/")) return true;
            }
            if (s.contains("displayId=" + displayId) && s.contains(pkg + "/")) return true;
        }
        s = Privilege.exec("dumpsys activity activities");
        if (s == null) return false;
        String[] parts = s.split("displayId=");
        for (String p : parts) {
            int nl = p.indexOf('\n');
            String head = (nl < 0 ? p : p.substring(0, nl)).trim();
            String num = head.split("\\s+")[0];
            // 必须精确匹配数字，否则 displayId=2 会误命中 20/21 开头的段
            if (!String.valueOf(displayId).equals(num)) continue;
            if (p.contains("I=" + pkg + "/") || p.contains(pkg + "/")) return true;
        }
        return false;
    }

    private String resolveComponent(String p) {
        if (p == null || p.isEmpty()) return null;
        try {
            Intent it = getPackageManager().getLaunchIntentForPackage(p);
            if (it != null && it.getComponent() != null)
                return it.getComponent().flattenToShortString();
        } catch (Exception ignored) {}
        return null;
    }

    private void doSwitch(String p, String l, String comp) {
        if (!casting) { broadcast("提示", "请先开始投屏"); return; }
        if (p == null || p.isEmpty()) return;
        if (comp == null || comp.isEmpty()) comp = resolveComponent(p);
        if ("app".equals(mode)) {
            int id = vscreen != null ? vscreen.id() : -1;
            if (id < 0 || comp == null) { broadcast("切换失败", "后台独立屏不可用"); return; }
            final String c = comp;
            new Thread(() -> {
                boolean ok = launchOnDisplay(id, p, c);
                main.post(() -> {
                    if (!ok) { broadcast("切换失败", "Shizuku 命令未成功"); return; }
                    pkg = p; label = l; component = c;
                    Config.pushRecent(this, p, l, c);
                    if (encoder != null) encoder.requestSync();
                    try { control.send(new JSONObject().put("cmd", "switch").put("pkg", p).put("label", l)); }
                    catch (Exception ignored) {}
                    updateNotification();
                    broadcast("正在投屏", l + " → " + tvName);
                });
            }, "lancast-switch").start();
        } else if ("share".equals(mode)) {
            // Android 14 应用屏幕共享：被捕获的应用只能由用户在系统对话框里选定，
            // 代码不能指定（AOSP isCallerAllowedToLaunchOnDisplay / T7 实测）。
            // 所以「换台」= 重新走一次开始投屏，在系统框里选另一个应用。
            broadcast("换台提示", "系统限制：请重新点【开始投屏】，在共享框里选「共享某个应用」→ " + l);
        } else {
            try {
                Intent it = getPackageManager().getLaunchIntentForPackage(p);
                if (it != null) { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it); }
            } catch (Exception ignored) {}
            pkg = p; label = l;
            try { control.send(new JSONObject().put("cmd", "switch").put("pkg", p).put("label", l)); }
            catch (Exception ignored) {}
            updateNotification();
            broadcast("整屏模式", "手机前台已切到 " + l);
        }
    }

    private void nextApp() {
        java.util.List<Config.Recent> list = Config.recent(this);
        if (list.isEmpty()) { broadcast("提示", "还没有常用应用"); return; }
        for (Config.Recent r : list) {
            if (!r.pkg.equals(pkg)) { doSwitch(r.pkg, r.label, r.component); return; }
        }
        doSwitch(list.get(0).pkg, list.get(0).label, list.get(0).component);
    }

    /**
     * 对齐 scrcpy SurfaceEncoder：异常先判 stopped，再经 TerminationListener 上抛；
     *  Controller 有 TYPE_RESET_VIDEO 专门用来复位视频，而不是整条链路判死。
     * 这里同样：写帧失败先请电视端复位解码器并自动恢复一次，控制通道还在就绝不叫用户操作。
     */
    private volatile long castReadyAt;
    private volatile boolean recovering;
    private void streamBroken(IOException e) {
        String kind = e.getClass().getSimpleName() + ": " + e.getMessage();
        long since = castReadyAt == 0 ? -1 : System.currentTimeMillis() - castReadyAt;
        RuntimeLog.e("VIDEO", "写帧失败 " + kind + " 距就绪 " + since + "ms casting=" + casting);
        if (!casting || recovering) return;
        if (control != null && control.isConnected()) {
            recovering = true;
            CastState.transition(this, CastState.Phase.STARTING,
                    "视频写入失败 " + kind + "（距上屏 " + since + "ms），控制通道仍在",
                    "已自动请电视端复位解码器并恢复画面", "导出全部日志");
            RuntimeLog.event("RECOVER", "请求电视端 reset_decoder，自动恢复一次");
            try { control.send(new JSONObject().put("cmd", "reset_decoder")); }
            catch (Exception ignored) {}
            main.postDelayed(() -> {
                recovering = false;
                if (casting) RuntimeLog.event("RECOVER", "自动恢复窗口结束，仍在投屏");
            }, 4000);
            return;
        }
        // 控制通道也断 = 电视端整体退出：自动重连一次，不指挥用户
        recovering = true;
        CastState.transition(this, CastState.Phase.CONNECTING,
                "视频写入失败 " + kind + "，且控制通道已断开（电视端可能已退出）",
                "正在自动重连一次", "导出全部日志");
        RuntimeLog.event("RECOVER", "电视端整体不可达，自动重连一次");
        main.postDelayed(() -> {
            recovering = false;
            if (!casting) startService(Starter.build(this, host, code, mode, pkg, label, component, audio, null));
        }, 1200);
    }

    private void fail(String msg) {
        String ad = adviceFor(msg);
        RuntimeLog.e("FAIL", msg + " | 建议=" + ad);
        CastState.transition(this, CastState.Phase.FAILED, msg, ad, "导出全部日志（菜单 → 日志与诊断）");
        LinkStatus.fail(this, msg, ad);
        broadcast("失败", msg);
        clean(false);
        casting = false;
        stopForeground(true);
        stopSelf();
    }

    /** 失败原因 → 用户下一步该点哪个按钮，首页状态卡与导出日志共用。 */
    private static String adviceFor(String msg) {
        if (msg == null) return "";
        if (msg.contains("不可信公开屏") || msg.contains("后台屏建不起来")
                || msg.contains("am start --display") || msg.contains("应用未能落到后台屏"))
            return "改用【单应用共享投屏】，点开始投屏后选「共享某个应用」";
        if (msg.contains("刚上屏") || msg.contains("解码异常"))
            return "已自动复位解码器；若仍无画面，点【拉取电视日志】";
        if (msg.contains("配对码")) return "核对电视屏幕上的 6 位配对码";
        if (msg.contains("连不上电视")) return "确认手机与电视同一 WiFi，核对电视端显示的 IP";
        if (msg.contains("共享授权") || msg.contains("共享令牌") || msg.contains("系统共享虚拟屏"))
            return "重新点【开始投屏】，在系统框里选「共享某个应用」";
        return "重试一次；仍失败就导出全部日志查看两端记录";
    }

    /**
     * 对齐 scrcpy Controller.resetVideo()：只换下游视频通道，编码器与虚拟屏不动。
     * sink 每帧读取最新的 videoOut，所以换 socket 后编码流自动接上，不需要重启编码器、
     * 不需要重新授权 MediaProjection、不需要用户点任何按钮。
     */
    private void openVideoSocket() throws IOException {
        Socket s = new Socket();
        // 对齐 scrcpy DesktopConnection.SEND_TIMEOUT_MS：写阻塞不能挂死整条链路
        s.connect(new InetSocketAddress(host, Protocol.VIDEO_PORT), 5000);
        s.setSoTimeout(3000);
        s.setTcpNoDelay(true);
        s.setSendBufferSize(512 * 1024);
        Socket oldS = videoSocket;
        OutputStream oldOut = videoOut;
        videoSocket = s;
        videoOut = s.getOutputStream();
        if (oldOut != null) try { oldOut.close(); } catch (Exception ignored) {}
        if (oldS != null) try { oldS.close(); } catch (Exception ignored) {}
        RuntimeLog.i("VIDEO", "视频通道已" + (casting ? "重建" : "连接") + " " + host + ":" + Protocol.VIDEO_PORT);
        LinkStatus.mark(this, LinkStatus.VIDEO, true, host + ":" + Protocol.VIDEO_PORT);
    }

    private void rebuildVideo() {
        if (!casting) return;
        try {
            CastState.transition(this, CastState.Phase.STARTING, "旧视频通道已关闭",
                    "正在重连电视端视频端口", "导出全部日志");
            openVideoSocket();
            RuntimeLog.event("RECOVER", "视频通道自动恢复完成，编码器与已选应用保留");
            CastState.transition(this, CastState.Phase.CASTING, "画面已恢复",
                    "", "导出全部日志");
        } catch (Exception e) {
            RuntimeLog.e("RECOVER", "自动重建视频通道失败: " + e);
            fail("自动恢复失败：" + e.getClass().getSimpleName());
        }
    }

    private void stopCast(boolean tellTv) {
        casting = false;
        clean(tellTv);
        broadcast("已停止", "");
        stopForeground(true);
    }

    private void clean(boolean tellTv) {
        RuntimeLog.i("CLEAN", "清理链路 tellTv=" + tellTv);
        watchdogOn = false;
        castReadyAt = 0;
        if (encoder != null) encoder.stop();
        try { if (mirror != null) mirror.release(); } catch (Exception ignored) {}
        if (vscreen != null) vscreen.release();
        try { if (projection != null && projectionCb != null) projection.unregisterCallback(projectionCb); }
        catch (Exception ignored) {}
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projectionCb = null;
        if (control != null && tellTv) {
            try { control.send(new JSONObject().put("cmd", "stop")); } catch (Exception ignored) {}
        }
        try { if (videoOut != null) Protocol.writeFrame(videoOut, Protocol.T_EOS, new byte[0], 0, 0); }
        catch (Exception ignored) {}
        if (control != null) control.close();
        try { if (videoSocket != null) videoSocket.close(); } catch (Exception ignored) {}
        videoOut = null; videoSocket = null; encoder = null; mirror = null;
        vscreen = null; projection = null; control = null;
        if (starter != null) starter.interrupt();
    }

    /** 对齐 scrcpy 的会话守护：空闲心跳保活 + 通道健康检查，断了明确失败而非黑屏挂着。 */
    private volatile boolean watchdogOn;
    private void startWatchdog() {
        watchdogOn = true;
        Thread t = new Thread(() -> {
            while (watchdogOn && casting) {
                try { Thread.sleep(5000); } catch (InterruptedException e) { break; }
                if (!watchdogOn || !casting) break;
                try {
                    OutputStream o = videoOut;
                    if (o == null) { RuntimeLog.e("WATCHDOG", "视频通道已断开"); main.post(() -> fail("视频通道已断开")); break; }
                    Protocol.writeFrame(o, Protocol.T_HEARTBEAT, new byte[0], 0, 0);
                } catch (IOException e) {
                    RuntimeLog.e("WATCHDOG", "心跳发送失败: " + e);
                    main.post(() -> fail("心跳发送失败，码流中断")); break;
                }
                ControlClient c = control;
                if (c != null && !c.isConnected()) controlCb.onGone();
            }
        }, "lancast-watchdog");
        t.setDaemon(true);
        t.start();
    }

    /** 每一步都落盘：Activity 切走后 statusReceiver 已注销，回来仍能读到卡在哪一步。 */
    private void report(String step) {
        RuntimeLog.i("STEP", step);
        Config.setStep(this, step);
        main.post(() -> broadcast("正在连接", step));
    }

    private static String shortDiag(String d) {
        if (d == null) return "Shizuku 通道未就绪";
        String s = d.replace("__EXIT__", "").replace('\n', ' ').trim();
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private void broadcast(String state, String detail) {
        if (casting && vscreen != null && "app".equals(mode)) {
            detail = (detail == null ? "" : detail)
                    + (vscreen.isShellMode() ? " · 可信后台屏" : " · 公开屏");
        }
        RuntimeLog.i("STATE", "状态=" + state + " | " + (detail == null ? "" : detail));
        Config.setStatus(this, state, detail, casting);
        sendBroadcast(new Intent(ACTION_STATUS).setPackage(getPackageName())
                .putExtra("state", state).putExtra("detail", detail).putExtra("casting", casting));
    }

    // ===== 电视日志回传：请求 → 分块接收 → 落盘 → 导出 =====
    private String tvLogId;
    private int tvTotal, tvGot, tvExpectSeq;
    private StringBuilder tvBuf;
    private boolean tvLogPending;

    /** 向电视请求详细日志；没投屏时也自建一条轻量控制连接，不弹共享框、不占前台。 */
    private void requestTvLogs() {
        if (!ensureLogControl()) return;
        ControlClient c = control;
        tvLogId = null; tvTotal = 0; tvGot = 0; tvExpectSeq = 0;
        tvBuf = new StringBuilder(); tvLogPending = true;
        try {
            boolean ok = c.send(new JSONObject().put("cmd", "get_logs"));
            RuntimeLog.event("TVLOG", "已请求电视日志，等待电视回传 发送=" + ok);
            broadcast("电视日志", ok ? "已请求，等待电视回传…" : "请求发送失败，检查控制通道");
        } catch (Exception e) {
            RuntimeLog.e("TVLOG", "请求构造失败 " + e);
            broadcast("电视日志", "请求失败：" + e);
            return;
        }
        main.postDelayed(() -> {
            if (!tvLogPending && tvLogId == null) return;
            RuntimeLog.w("TVLOG", "回传超时：收到 " + tvGot + "/" + tvTotal + " 块");
            broadcast("电视日志", "回传超时（" + tvGot + "/" + tvTotal
                    + " 块），可重试；电视端也可连按两次【信息】键回传");
            clearTvLogSession();
        }, 9000);
    }

    /** 无投屏时用 remembered IP/配对码建一条仅收日志的控制连接。 */
    private boolean ensureLogControl() {
        ControlClient c = control;
        if (c != null && c.isConnected()) return true;
        String h = Config.lastHost(this), cd = Config.lastCode(this);
        if (h == null || h.isEmpty()) {
            RuntimeLog.w("TVLOG", "无已记住的电视 IP");
            broadcast("电视日志", "先在【设置→同一 WiFi 下的电视】里选电视或手动填 IP");
            return false;
        }
        ControlClient n = new ControlClient();
        if (!n.connect(h, controlCb)) {
            RuntimeLog.e("TVLOG", "日志控制连接失败 " + h);
            broadcast("电视日志", "连不上电视 " + h + "，检查同一 WiFi 与 IP");
            return false;
        }
        control = n;
        try {
            n.send(new JSONObject().put("cmd", "hello").put("code", cd == null ? "" : cd)
                    .put("device", Build.MODEL).put("v", Protocol.VERSION));
        } catch (Exception ignored) {}
        RuntimeLog.event("TVLOG", "为日志建立轻量控制连接 " + h);
        // 非投屏时的连接不常驻，20 秒后回收，避免占着电视的控制端口
        main.postDelayed(() -> {
            ControlClient x = control;
            if (x == n && !casting && tvLogId == null && !tvLogPending) {
                x.close();
                if (control == x) control = null;
                RuntimeLog.i("TVLOG", "轻量控制连接已回收");
            }
        }, 20000);
        return true;
    }

    private void onTvLogChunk(JSONObject j) {
        String id = j.optString("id", "");
        if (tvLogId == null) {
            // 电视端遥控器「一键回传」主动推送：没有请求会话也要收
            tvLogId = id; tvTotal = 0; tvGot = 0; tvExpectSeq = 0;
            tvBuf = new StringBuilder(); tvLogPending = false;
            RuntimeLog.event("TVLOG", "日志块到达 id=" + id + "（本端请求或电视主动回传）");
            broadcast("电视日志", "电视端正在主动回传日志…");
        }

        int seq = j.optInt("seq", -1), total = j.optInt("total", -1);
        if (!id.equals(tvLogId)) { RuntimeLog.w("TVLOG", "忽略旧会话块 id=" + id); return; }
        if (seq != tvExpectSeq) {
            RuntimeLog.e("TVLOG", "块序号不连续 期望=" + tvExpectSeq + " 实际=" + seq);
            return;
        }
        tvTotal = total;
        tvBuf.append(j.optString("text", ""));
        tvExpectSeq++;
        tvGot++;
        if (tvGot == 1 || tvGot % 5 == 0)
            broadcast("电视日志", "接收中 " + tvGot + "/" + tvTotal + " 块");
    }

    private void onTvLogEnd(JSONObject j) {
        if (tvLogId == null || !j.optString("id", "").equals(tvLogId)) return;
        tvLogPending = false;
        int total = j.optInt("total", tvTotal);
        if (tvGot < total) {
            RuntimeLog.e("TVLOG", "回传提前结束，缺 " + (total - tvGot) + " 块");
            broadcast("电视日志", "回传不完整（" + tvGot + "/" + total + "），已保存收到的部分");
        } else {
            RuntimeLog.event("TVLOG", "回传完成 " + tvGot + " 块 / " + j.optInt("lines", 0) + " 行");
        }
        boolean ok = RuntimeLog.saveTvLog(this, tvBuf.toString(), tvGot, total);
        broadcast("电视日志", ok ? "已收到电视日志 " + tvGot + "/" + total
                + " 块，可在【导出全部日志】里带上它" : "保存电视日志失败，见手机日志");
        clearTvLogSession();
        if (!casting) {
            main.postDelayed(() -> {
                ControlClient c = control;
                if (c != null && !casting) {
                    c.close();
                    control = null;
                    RuntimeLog.i("TVLOG", "回传完成，轻量控制连接关闭");
                }
            }, 12000);
        }
    }

    private void clearTvLogSession() {
        tvLogId = null; tvBuf = null; tvTotal = 0; tvGot = 0; tvExpectSeq = 0;
        tvLogPending = false;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        sInstance = null;
        clean(false);
        super.onDestroy();
    }
}
