package com.lancast.phone;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.widget.Toast;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import rikka.shizuku.Shizuku;

/**
 * 应用进程这一侧：管理 Shizuku 授权、绑定 shell 进程里的中继服务（RelayService），
 * 并向界面提供投屏状态与操作入口。
 */
final class RelayClient {
    interface Listener {
        void onChanged();
    }

    static final int SZ_MISSING = 0;   // Shizuku 没运行
    static final int SZ_NEED_PERM = 1; // 运行中但还没授权给本应用
    static final int SZ_READY = 2;
    static final int SZ_OLD = 3;       // Shizuku 版本过旧

    private static RelayClient inst;

    static synchronized RelayClient get(Context c) {
        if (inst == null) {
            inst = new RelayClient(c.getApplicationContext());
        }
        return inst;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private volatile IRelayService relay;
    private boolean binding;
    private boolean inited;
    private Shizuku.UserServiceArgs args;

    volatile int castState = RelayService.ST_IDLE;
    volatile String castMsg = "";
    volatile String castPkg;
    volatile String castLabel;
    volatile String castTvName;
    volatile String castTvHost;
    private volatile int castTvPort = Proto.TV_PORT;

    private RelayClient(Context app) {
        this.app = app;
    }

    // ------------------------------------------------------------ Shizuku

    private final Shizuku.OnBinderReceivedListener binderReceived = new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            refresh();
        }
    };

    private final Shizuku.OnBinderDeadListener binderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            relay = null;
            binding = false;
            castState = RelayService.ST_IDLE;
            castPkg = null;
            notifyChanged();
        }
    };

    private final Shizuku.OnRequestPermissionResultListener permResult =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    refresh();
                }
            };

    synchronized void init() {
        if (inited) {
            return;
        }
        inited = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived);
            Shizuku.addBinderDeadListener(binderDead);
            Shizuku.addRequestPermissionResultListener(permResult);
        } catch (Throwable ignored) {
        }
    }

    int shizukuState() {
        try {
            if (!Shizuku.pingBinder()) {
                return SZ_MISSING;
            }
            if (Shizuku.isPreV11()) {
                return SZ_OLD;
            }
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ? SZ_READY : SZ_NEED_PERM;
        } catch (Throwable t) {
            return SZ_MISSING;
        }
    }

    void requestPermission() {
        try {
            if (Shizuku.isPreV11()) {
                toast("Shizuku 版本过旧，请先更新 Shizuku");
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast("你之前拒绝过授权，请到 Shizuku 的「已授权应用」里手动打开本应用");
                return;
            }
            Shizuku.requestPermission(1001);
        } catch (Throwable t) {
            toast("无法请求授权：" + t.getMessage());
        }
    }

    void refresh() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (shizukuState() == SZ_READY && relay == null && !binding) {
                    bind();
                }
                notifyChanged();
            }
        });
    }

    private Shizuku.UserServiceArgs userServiceArgs() {
        if (args == null) {
            args = new Shizuku.UserServiceArgs(new ComponentName(app.getPackageName(), RelayService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("relay")
                    .debuggable(false)
                    .version(BuildConfig.VERSION_CODE); // 升级应用后，Shizuku 会自动用新代码重启中继
        }
        return args;
    }

    private void bind() {
        try {
            binding = true;
            Shizuku.bindUserService(userServiceArgs(), conn);
        } catch (Throwable t) {
            binding = false;
            toast("启动中继服务失败：" + t.getMessage());
        }
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (binder == null || !binder.pingBinder()) {
                return;
            }
            IRelayService r = IRelayService.Stub.asInterface(binder);
            relay = r;
            try {
                r.setCallback(cb);
            } catch (RemoteException ignored) {
            }
            notifyChanged();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            relay = null;
            binding = false;
            castState = RelayService.ST_IDLE;
            castPkg = null;
            notifyChanged();
        }
    };

    private final IRelayCallback.Stub cb = new IRelayCallback.Stub() {
        @Override
        public void onState(final int state, final String message) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    handleState(state, message);
                }
            });
        }
    };

    private void handleState(int state, String message) {
        castState = state;
        castMsg = message == null ? "" : message;
        if (state == RelayService.ST_CASTING) {
            CastService.update(app, castLabel + " → " + castTvName);
        } else if (state == RelayService.ST_IDLE || state == RelayService.ST_ERROR
                || state == RelayService.ST_PIN) {
            castPkg = null;
            CastService.stop(app);
        }
        notifyChanged();
    }

    // ------------------------------------------------------------ 状态

    void addListener(Listener l) {
        listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyChanged() {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : listeners) {
                    l.onChanged();
                }
            }
        });
    }

    void toast(final String s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(app, s, Toast.LENGTH_LONG).show();
            }
        });
    }

    boolean isRelayReady() {
        return relay != null;
    }

    boolean isCasting() {
        return castState == RelayService.ST_CONNECTING || castState == RelayService.ST_CASTING;
    }

    // ------------------------------------------------------------ 操作

    void startCast(String host, int port, String tvName, String pkg, String label) {
        IRelayService r = relay;
        if (r == null) {
            toast("中继服务还没就绪，请稍后再试");
            return;
        }
        int[] q = Prefs.QUALITY[Prefs.quality(app)];
        castPkg = pkg;
        lastPkg = pkg;
        castLabel = label;
        castTvName = tvName;
        castTvHost = host;
        castTvPort = port;
        castState = RelayService.ST_CONNECTING;
        castMsg = "正在连接电视…";
        try {
            r.startCast(host, port, Prefs.pin(app, host), app.getApplicationInfo().sourceDir, pkg, label,
                    q[0], q[1], q[2], q[3], q[4], Prefs.audio(app), Prefs.restart(app));
            CastService.start(app, label + " → " + tvName);
        } catch (RemoteException e) {
            castState = RelayService.ST_ERROR;
            castMsg = "与中继服务通信失败：" + e.getMessage();
        }
        notifyChanged();
    }

    /** 配对码被拒绝并重新输入后，按上一次的参数重新开始。 */
    void retryLast() {
        if (castTvHost != null && castLabel != null) {
            String pkg = lastPkg;
            if (pkg != null) {
                startCast(castTvHost, castTvPort, castTvName, pkg, castLabel);
            }
        }
    }

    private volatile String lastPkg;

    /** 用户看过/处理过错误或配对码提示后，回到空闲状态。 */
    void acknowledge() {
        if (castState == RelayService.ST_PIN || castState == RelayService.ST_ERROR) {
            castState = RelayService.ST_IDLE;
            castMsg = "";
            notifyChanged();
        }
    }

    void switchApp(String pkg, String label) {
        IRelayService r = relay;
        if (r == null) {
            return;
        }
        castPkg = pkg;
        castLabel = label;
        lastPkg = pkg;
        try {
            r.switchApp(pkg, label, Prefs.restart(app));
            CastService.update(app, label + " → " + castTvName);
        } catch (RemoteException ignored) {
        }
        notifyChanged();
    }

    /** 强制重启当前投屏的应用（先停止再在虚拟屏里重新启动）。 */
    void restartApp() {
        IRelayService r = relay;
        String pkg = castPkg;
        if (r == null || pkg == null) {
            return;
        }
        try {
            r.switchApp(pkg, castLabel, true);
        } catch (RemoteException ignored) {
        }
    }

    void stopCast() {
        IRelayService r = relay;
        if (r != null) {
            try {
                r.stopCast();
            } catch (RemoteException ignored) {
            }
        }
        castPkg = null;
        castState = RelayService.ST_IDLE;
        CastService.stop(app);
        notifyChanged();
    }

    void touch(int action, float u, float v) {
        IRelayService r = relay;
        if (r != null) {
            try {
                r.touch(action, u, v);
            } catch (RemoteException ignored) {
            }
        }
    }

    void key(int action, int keycode, int repeat) {
        IRelayService r = relay;
        if (r != null) {
            try {
                r.key(action, keycode, repeat);
            } catch (RemoteException ignored) {
            }
        }
    }

    void pasteText(String text) {
        IRelayService r = relay;
        if (r != null) {
            try {
                r.pasteText(text);
            } catch (RemoteException ignored) {
            }
        }
    }

    int previewPort() {
        IRelayService r = relay;
        if (r == null) {
            return 0;
        }
        try {
            return r.getPreviewPort();
        } catch (RemoteException e) {
            return 0;
        }
    }

    String previewToken() {
        IRelayService r = relay;
        if (r == null) {
            return "";
        }
        try {
            return r.getPreviewToken();
        } catch (RemoteException e) {
            return "";
        }
    }

    String fetchLog() {
        IRelayService r = relay;
        if (r == null) {
            return "（中继服务未连接）";
        }
        try {
            return r.getLog();
        } catch (RemoteException e) {
            return "读取日志失败：" + e;
        }
    }
}
