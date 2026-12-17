package com.lancast.phone;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 中继服务：由 Shizuku 以 shell 权限启动（独立进程），整个投屏流水线都跑在这里：
 *
 * 1. 启动 scrcpy-server（官方服务端，负责：创建后台虚拟屏、在虚拟屏里启动应用、H.264 编码、
 *    音频采集、触摸/按键注入），通过本地抽象套接字与它通信；
 * 2. 把视频/音频转发给电视（TCP），同时给手机里的「遥控预览」转发一份视频；
 * 3. 把电视遥控器按键、手机遥控界面的触摸 翻译成 scrcpy 控制消息。
 */
public class RelayService extends IRelayService.Stub {
    private static final String TAG = "LanCastRelay";

    /** 必须与 CI 下载的 scrcpy-server 版本一致。 */
    static final String SERVER_VERSION = "4.0";
    private static final String SERVER_JAR = "/data/local/tmp/lancast-scrcpy-server-" + SERVER_VERSION + ".jar";
    private static final String SERVER_CLASS = "com.genymobile.scrcpy.Server";
    private static final String SCID_PREFIX = "5cc";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    static final int ST_IDLE = 0;
    static final int ST_CONNECTING = 1;
    static final int ST_CASTING = 2;
    static final int ST_ERROR = 3;
    static final int ST_PIN = 4;

    private final Object lock = new Object();
    private volatile IRelayCallback callback;
    private Session session;
    private volatile int state = ST_IDLE;
    private final ArrayDeque<String> logs = new ArrayDeque<String>();

    public RelayService() {
        log("relay up: uid=" + android.os.Process.myUid() + " pid=" + android.os.Process.myPid()
                + " sdk=" + Build.VERSION.SDK_INT + " " + Build.MANUFACTURER + " " + Build.MODEL);
    }

    // ------------------------------------------------------------ AIDL

    @Override
    public void destroy() {
        log("destroy");
        stopInternal("服务已销毁");
        System.exit(0);
    }

    @Override
    public void setCallback(IRelayCallback cb) {
        callback = cb;
    }

    @Override
    public void startCast(String tvHost, int tvPort, String pin, String apkPath, String pkg, String label,
                          int width, int height, int dpi, int bitrate, int fps, int audioMode,
                          boolean forceStop) {
        Session old;
        Session s = new Session(tvHost, tvPort, pin, apkPath, pkg, label, width, height, dpi, bitrate, fps,
                audioMode, forceStop);
        synchronized (lock) {
            old = session;
            session = s;
        }
        if (old != null) {
            old.close("重新开始", -1);
        }
        s.begin();
    }

    @Override
    public void switchApp(String pkg, String label, boolean forceStop) {
        Session s = session;
        if (s != null) {
            s.switchApp(pkg, label, forceStop);
        }
    }

    @Override
    public void stopCast() {
        stopInternal("已停止投屏");
    }

    @Override
    public void touch(int action, float u, float v) {
        Session s = session;
        if (s != null) {
            s.injectTouch(action, u, v);
        }
    }

    @Override
    public void key(int action, int keycode, int repeat) {
        Session s = session;
        if (s != null) {
            s.injectKey(action, keycode, repeat);
        }
    }

    @Override
    public void pasteText(String text) {
        Session s = session;
        if (s != null && text != null) {
            s.pasteText(text);
        }
    }

    @Override
    public void requestKeyframe() {
        Session s = session;
        if (s != null) {
            s.requestKeyframe();
        }
    }

    @Override
    public int getPreviewPort() {
        Session s = session;
        return s == null ? 0 : s.previewPort;
    }

    @Override
    public String getPreviewToken() {
        Session s = session;
        return s == null ? "" : s.previewToken;
    }

    @Override
    public String getLog() {
        synchronized (logs) {
            StringBuilder sb = new StringBuilder();
            for (String s : logs) {
                sb.append(s).append('\n');
            }
            return sb.toString();
        }
    }

    @Override
    public int getState() {
        return state;
    }

    // --------------------------------------------------------- helpers

    private void stopInternal(String why) {
        Session s;
        synchronized (lock) {
            s = session;
            session = null;
        }
        if (s != null) {
            s.close(why, ST_IDLE);
        } else {
            setState(ST_IDLE, why);
        }
    }

    private void log(String s) {
        Log.i(TAG, s);
        synchronized (logs) {
            logs.addLast(s);
            while (logs.size() > 250) {
                logs.removeFirst();
            }
        }
    }

    private void setState(int st, String msg) {
        state = st;
        log("state=" + st + " " + msg);
        IRelayCallback cb = callback;
        if (cb != null) {
            try {
                cb.onState(st, msg == null ? "" : msg);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        return m != null && m.length() > 0 ? m : t.toString();
    }

    private static void closeSock(LocalSocket s) {
        if (s == null) {
            return;
        }
        try {
            s.shutdownInput();
        } catch (Throwable ignored) {
        }
        try {
            s.shutdownOutput();
        } catch (Throwable ignored) {
        }
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    private static byte[] wire(int type, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        byte[] w = new byte[5 + len];
        w[0] = (byte) type;
        Proto.put32(w, 1, len);
        if (len > 0) {
            System.arraycopy(payload, 0, w, 5, len);
        }
        return w;
    }

    private static byte[] frameWire(boolean key, long pts, byte[] data) {
        byte[] w = new byte[14 + data.length];
        w[0] = (byte) Proto.T_FRAME;
        Proto.put32(w, 1, 9 + data.length);
        w[5] = (byte) (key ? 1 : 0);
        Proto.put64(w, 6, pts);
        System.arraycopy(data, 0, w, 14, data.length);
        return w;
    }

    private static final String[][] PS_VARIANTS = {
            {"ps", "-A", "-o", "PID,ARGS"},
            {"ps", "-A", "-o", "pid,args"},
    };

    /**
     * 杀掉残留的 scrcpy 服务端，避免旧虚拟屏占着。
     * onlyScid 为 null：杀掉所有本应用启动过的（scid 都以 5bc 开头）；否则只杀这一个 scid。
     * 会话关闭后的延迟清理必须只杀自己的，否则会误杀紧接着启动的新会话。
     */
    private void killStale(String onlyScid) {
        for (String[] cmd : PS_VARIANTS) {
            try {
                Process p = Runtime.getRuntime().exec(cmd);
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), UTF8));
                List<String> lines = new ArrayList<String>();
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
                if (p.waitFor() != 0) {
                    continue; // 这种写法本机 ps 不支持，换下一种
                }
                int me = android.os.Process.myPid();
                for (String l : lines) {
                    String want = "scid=" + (onlyScid != null ? onlyScid : SCID_PREFIX);
                    if (l.contains(SERVER_CLASS) && l.contains(want)) {
                        String t = l.trim();
                        int sp = t.indexOf(' ');
                        if (sp > 0) {
                            int pid = Integer.parseInt(t.substring(0, sp).trim());
                            if (pid != me) {
                                log("kill stale scrcpy pid=" + pid);
                                android.os.Process.killProcess(pid);
                            }
                        }
                    }
                }
                return;
            } catch (Throwable t) {
                log("killStale: " + t);
            }
        }
    }

    private void extractServer(String apkPath) throws IOException {
        File out = new File(SERVER_JAR);
        ZipFile zf = new ZipFile(apkPath);
        try {
            ZipEntry e = zf.getEntry("assets/scrcpy-server.jar");
            if (e == null) {
                throw new IOException("安装包里缺少 scrcpy-server（请使用 CI 构建的安装包）");
            }
            long size = e.getSize();
            if (out.exists() && size > 0 && out.length() == size) {
                return; // 文件名带版本号，大小一致就认为已是最新
            }
            File tmp = new File(SERVER_JAR + ".tmp");
            InputStream in = zf.getInputStream(e);
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                }
            } finally {
                fo.close();
                in.close();
            }
            if (!tmp.renameTo(out)) {
                throw new IOException("无法写入 " + SERVER_JAR);
            }
            out.setReadable(true, false);
            log("extracted scrcpy-server (" + size + " bytes)");
        } finally {
            zf.close();
        }
    }

    // ------------------------------------------------------------------

    private static final class PinRejected extends IOException {
        PinRejected(String m) {
            super(m);
        }
    }

    /** 一条已编码好的网络消息（含头），可在多个观众之间共享。 */
    private static final class Wire {
        static final int CTRL = 0;
        static final int VIDEO = 1;
        static final int AUDIO = 2;

        final int kind;
        final byte[] data;
        final boolean key;

        Wire(int kind, byte[] data, boolean key) {
            this.kind = kind;
            this.data = data;
            this.key = key;
        }
    }

    private final class Session {
        final String tvHost;
        final int tvPort;
        final String pin;
        final String apkPath;
        final String pkg0;
        volatile String label;
        final int width;
        final int height;
        final int dpi;
        final int bitrate;
        final int fps;
        final int audioMode;
        final boolean forceStop;
        final String scidHex;
        final String previewToken;

        volatile boolean closed;
        volatile boolean gotAll;
        volatile boolean gotFirst;
        volatile boolean exited;
        volatile int curW;
        volatile int curH;
        volatile byte[] lastSessionWire;
        volatile byte[] lastConfigWire;
        volatile long lastWake;
        volatile long lastKeyReq;
        volatile int previewPort;

        Viewer tv;
        final List<Viewer> viewers = new CopyOnWriteArrayList<Viewer>();
        LocalServerSocket listen;
        Process proc;
        LocalSocket vSock;
        LocalSocket aSock;
        LocalSocket cSock;
        volatile OutputStream ctl;
        final Object ctlLock = new Object();
        ServerSocket previewServer;
        final ArrayList<String> procLog = new ArrayList<String>();

        Session(String tvHost, int tvPort, String pin, String apkPath, String pkg, String label, int width,
                int height, int dpi, int bitrate, int fps, int audioMode, boolean forceStop) {
            this.tvHost = tvHost;
            this.tvPort = tvPort;
            this.pin = pin;
            this.apkPath = apkPath;
            this.pkg0 = pkg;
            this.label = label;
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.bitrate = bitrate;
            this.fps = fps;
            this.audioMode = audioMode;
            this.forceStop = forceStop;
            int scid = 0x5cc00000 | new Random().nextInt(0x100000);
            this.scidHex = String.format("%08x", scid);
            this.previewToken = Long.toHexString(new SecureRandom().nextLong() & Long.MAX_VALUE);
        }

        void begin() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    runStartup();
                }
            }, "relay-start").start();
        }

        private void runStartup() {
            try {
                setState(ST_CONNECTING, "正在连接电视…");
                killStale(null);
                connectTv();
                if (closed) {
                    return;
                }
                startPreviewServer();
                extractServer(apkPath);
                boolean ok = launchAndConnect(false);
                if (!ok && !closed) {
                    log("完整参数启动失败，改用精简参数重试");
                    killStale(null);
                    ok = launchAndConnect(true);
                }
                if (closed) {
                    return;
                }
                if (!ok) {
                    throw new IOException("无法启动 scrcpy 服务端\n" + tailLog());
                }
                setState(ST_CONNECTING, "正在后台启动应用…");
                startPumps();
            } catch (PinRejected e) {
                close(e.getMessage(), ST_PIN);
            } catch (Throwable t) {
                if (!closed) {
                    log("startup failed: " + t);
                    close(brief(t), ST_ERROR);
                }
            }
        }

        // ------------------------------------------------ 连接电视

        private void connectTv() throws IOException {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(tvHost, tvPort), 4000);
            s.setTcpNoDelay(true);
            s.setSoTimeout(6000);
            OutputStream os = s.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 14));
            String name = Build.MODEL == null ? "手机" : Build.MODEL;
            Proto.writeMsg(os, Proto.T_HELLO, (Proto.MAGIC + "\n" + pin + "\n" + name).getBytes(UTF8));
            int[] t = new int[1];
            byte[] r = Proto.readMsg(in, t);
            if (t[0] == Proto.T_HELLO_FAIL) {
                s.close();
                throw new PinRejected(new String(r, UTF8));
            }
            if (t[0] != Proto.T_HELLO_OK) {
                s.close();
                throw new IOException("电视端应答异常，请确认电视端已更新");
            }
            s.setSoTimeout(0);
            Viewer v = new Viewer(s, os, true, in);
            tv = v;
            viewers.add(v);
            v.start();
            log("TV connected: " + new String(r, UTF8));
        }

        // ------------------------------------------------ 本机预览

        private void startPreviewServer() {
            ServerSocket ss = null;
            for (int p = Proto.PREVIEW_PORT; p < Proto.PREVIEW_PORT + 20 && ss == null; p++) {
                try {
                    ServerSocket t = new ServerSocket();
                    t.setReuseAddress(true);
                    t.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), p));
                    ss = t;
                    previewPort = p;
                } catch (IOException e) {
                    ss = null;
                }
            }
            previewServer = ss;
            if (ss == null) {
                log("preview server unavailable");
                return;
            }
            final ServerSocket server = ss;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    previewAcceptLoop(server);
                }
            }, "relay-preview").start();
        }

        private void previewAcceptLoop(ServerSocket server) {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(3000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 12));
                    int[] t = new int[1];
                    byte[] hello = Proto.readMsg(in, t);
                    String[] parts = new String(hello, UTF8).split("\n", -1);
                    if (t[0] != Proto.T_HELLO || parts.length < 2 || !previewToken.equals(parts[1])) {
                        s.close();
                        continue;
                    }
                    s.setSoTimeout(0);
                    Viewer v = new Viewer(s, s.getOutputStream(), false, in);
                    byte[] sw = lastSessionWire;
                    byte[] cw = lastConfigWire;
                    if (sw != null) {
                        v.q.offer(new Wire(Wire.CTRL, sw, false));
                    }
                    if (cw != null) {
                        v.q.offer(new Wire(Wire.CTRL, cw, false));
                    }
                    viewers.add(v);
                    v.start();
                } catch (Throwable t) {
                    if (closed) {
                        return;
                    }
                }
            }
        }

        // ------------------------------------------------ scrcpy 服务端

        private List<String> buildArgs(boolean minimal) {
            List<String> c = new ArrayList<String>();
            c.add("/system/bin/app_process");
            c.add("/");
            c.add(SERVER_CLASS);
            c.add(SERVER_VERSION);
            c.add("scid=" + scidHex);
            c.add("log_level=info");
            c.add("video=true");
            c.add("audio=" + (audioMode != 2));
            c.add("control=true");
            c.add("cleanup=false");
            c.add("power_on=false");
            c.add("clipboard_autosync=false");
            // scrcpy 4.0 新增：定期向系统报告用户活动，防止后台虚拟屏因长时间无操作而休眠黑屏。
            // 精简/完整两种模式都需要（兼容兜底模式往往更容易休眠）。
            c.add("keep_active=true");
            c.add("video_codec=h264");
            c.add("video_bit_rate=" + bitrate);
            c.add("max_fps=" + fps);
            c.add("new_display=" + width + "x" + height + "/" + dpi);
            c.add("start_app=" + (forceStop ? "+" : "") + pkg0);
            if (audioMode != 2) {
                c.add("audio_codec=raw");
            }
            if (!minimal) {
                c.add("video_codec_options=i-frame-interval=2");
                c.add("vd_system_decorations=false");
                c.add("display_ime_policy=hide");
                if (audioMode == 0 && Build.VERSION.SDK_INT >= 33) {
                    c.add("audio_source=playback");
                    c.add("audio_dup=true");
                }
            }
            return c;
        }

        private boolean launchAndConnect(boolean minimal) throws IOException {
            final LocalServerSocket ls = new LocalServerSocket("scrcpy_" + scidHex);
            listen = ls;
            exited = false;
            gotAll = false;
            synchronized (procLog) {
                procLog.clear();
            }
            ProcessBuilder pb = new ProcessBuilder(buildArgs(minimal));
            pb.environment().put("CLASSPATH", SERVER_JAR);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            proc = p;
            log("scrcpy 已启动（" + (minimal ? "精简参数" : "完整参数") + "）");

            new Thread(new Runnable() {
                @Override
                public void run() {
                    pumpProcessLog(p);
                }
            }, "relay-proclog").start();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    int code = -1;
                    try {
                        code = p.waitFor();
                    } catch (InterruptedException ignored) {
                    }
                    exited = true;
                    log("scrcpy 已退出，code=" + code);
                    try {
                        ls.close();
                    } catch (Throwable ignored) {
                    }
                    if (gotAll && !closed) {
                        close("scrcpy 服务端已退出(" + code + ")\n" + tailLog(), ST_ERROR);
                    }
                }
            }, "relay-procwait").start();

            final int need = audioMode == 2 ? 2 : 3;
            final LocalSocket[] got = new LocalSocket[3];
            final AtomicInteger n = new AtomicInteger();
            Thread acc = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        for (int i = 0; i < need; i++) {
                            got[i] = ls.accept();
                            n.incrementAndGet();
                        }
                    } catch (IOException ignored) {
                    }
                }
            }, "relay-accept");
            acc.start();
            try {
                acc.join(20000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                ls.close();
            } catch (Throwable ignored) {
            }
            if (n.get() < need) {
                for (int i = 0; i < n.get(); i++) {
                    closeSock(got[i]);
                }
                killProc();
                return false;
            }
            vSock = got[0];
            if (audioMode == 2) {
                cSock = got[1];
            } else {
                aSock = got[1];
                cSock = got[2];
            }
            ctl = cSock.getOutputStream();
            gotAll = true;
            return true;
        }

        private void pumpProcessLog(Process p) {
            try {
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), UTF8));
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (procLog) {
                        procLog.add(line);
                        if (procLog.size() > 80) {
                            procLog.remove(0);
                        }
                    }
                    log("scrcpy| " + line);
                }
            } catch (IOException ignored) {
            }
        }

        String tailLog() {
            synchronized (procLog) {
                int from = Math.max(0, procLog.size() - 10);
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < procLog.size(); i++) {
                    sb.append(procLog.get(i)).append('\n');
                }
                return sb.toString().trim();
            }
        }

        private void killProc() {
            final Process p = proc;
            if (p == null) {
                return;
            }
            p.destroy();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ignored) {
                    }
                    try {
                        p.destroyForcibly();
                    } catch (Throwable ignored) {
                    }
                }
            }, "relay-kill").start();
        }

        // ------------------------------------------------ 数据泵

        private void startPumps() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    videoPump();
                }
            }, "relay-video").start();
            if (aSock != null) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        audioPump();
                    }
                }, "relay-audio").start();
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    controlDrain();
                }
            }, "relay-ctl").start();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(15000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!closed && !gotFirst) {
                        close("虚拟屏里一直没有画面：这个应用可能没能在后台虚拟屏上启动。\n"
                                + "可以在设置里打开「投屏前重启应用」，或换一个应用试试。\n" + tailLog(), ST_ERROR);
                    }
                }
            }, "relay-watchdog").start();
        }

        private void videoPump() {
            try {
                vSock.setSoTimeout(20000);
                DataInputStream in = new DataInputStream(new BufferedInputStream(vSock.getInputStream(), 1 << 16));
                byte[] name = new byte[64];
                in.readFully(name);
                int codec = in.readInt();
                if (codec != 0x68323634) {
                    throw new IOException("视频编码不是 H.264（0x" + Integer.toHexString(codec) + "）");
                }
                vSock.setSoTimeout(0);
                byte[] hdr = new byte[12];
                while (!closed) {
                    in.readFully(hdr);
                    if ((hdr[0] & 0x80) != 0) {
                        onVideoSession(Proto.i32(hdr, 4), Proto.i32(hdr, 8)); // 会话包：新的视频尺寸
                        continue;
                    }
                    long ptsFlags = Proto.i64(hdr, 0);
                    int size = Proto.i32(hdr, 8);
                    if (size < 0 || size > 16 * 1024 * 1024) {
                        throw new IOException("bad packet size " + size);
                    }
                    byte[] data = new byte[size];
                    in.readFully(data);
                    boolean config = (ptsFlags & (1L << 62)) != 0;
                    boolean key = (ptsFlags & (1L << 61)) != 0;
                    long pts = ptsFlags & ((1L << 61) - 1);
                    if (config) {
                        onVideoConfig(data);
                    } else {
                        onVideoFrame(key, pts, data);
                    }
                }
            } catch (Throwable t) {
                if (!closed) {
                    close("视频流中断：" + brief(t) + "\n" + tailLog(), ST_ERROR);
                }
            }
        }

        private void onVideoSession(int w, int h) {
            curW = w;
            curH = h;
            byte[] p = new byte[8];
            Proto.put32(p, 0, w);
            Proto.put32(p, 4, h);
            byte[] wire = wire(Proto.T_SESSION, p);
            lastSessionWire = wire;
            broadcast(new Wire(Wire.CTRL, wire, false));
            log("video session " + w + "x" + h);
        }

        private void onVideoConfig(byte[] data) {
            byte[] wire = wire(Proto.T_CONFIG, data);
            lastConfigWire = wire;
            broadcast(new Wire(Wire.CTRL, wire, false));
        }

        private void onVideoFrame(boolean key, long pts, byte[] data) {
            if (!gotFirst) {
                gotFirst = true;
                setState(ST_CASTING, "投屏中");
                sendTitle(label);
            }
            broadcast(new Wire(Wire.VIDEO, frameWire(key, pts, data), key));
        }

        private void broadcast(Wire w) {
            for (Viewer v : viewers) {
                v.send(w);
            }
        }

        private void sendTitle(String title) {
            Viewer t = tv;
            if (t != null && title != null) {
                t.send(new Wire(Wire.CTRL, wire(Proto.T_TITLE, title.getBytes(UTF8)), false));
            }
        }

        private void audioPump() {
            try {
                aSock.setSoTimeout(20000);
                DataInputStream in = new DataInputStream(new BufferedInputStream(aSock.getInputStream(), 1 << 14));
                int codec = in.readInt();
                if (codec != 0x00726177) {
                    log("音频不可用（code=0x" + Integer.toHexString(codec) + "），仅投画面");
                    return;
                }
                aSock.setSoTimeout(0);
                byte[] f = new byte[5];
                Proto.put32(f, 0, 48000);
                f[4] = 2;
                Viewer t = tv;
                if (t != null) {
                    t.send(new Wire(Wire.CTRL, wire(Proto.T_AUDIO_FMT, f), false));
                }
                byte[] hdr = new byte[12];
                while (!closed) {
                    in.readFully(hdr);
                    int size = Proto.i32(hdr, 8);
                    if (size < 0 || size > (1 << 20)) {
                        throw new IOException("bad audio packet size " + size);
                    }
                    byte[] data = new byte[size];
                    in.readFully(data);
                    long flags = Proto.i64(hdr, 0);
                    if ((flags & (1L << 62)) != 0) {
                        continue; // 配置包（原始 PCM 不会有）
                    }
                    t = tv;
                    if (t != null) {
                        t.send(new Wire(Wire.AUDIO, wire(Proto.T_AUDIO, data), false));
                    }
                }
            } catch (Throwable t) {
                if (!closed) {
                    log("音频流结束：" + brief(t));
                }
            }
        }

        private void controlDrain() {
            try {
                InputStream in = cSock.getInputStream();
                byte[] b = new byte[4096];
                while (!closed && in.read(b) >= 0) {
                    // 服务端发来的设备消息（剪贴板等）直接丢弃
                }
            } catch (Throwable ignored) {
            }
        }

        // ------------------------------------------------ 控制

        void writeCtl(byte[] m) {
            OutputStream o = ctl;
            if (o == null || closed) {
                return;
            }
            try {
                synchronized (ctlLock) {
                    o.write(m);
                    o.flush();
                }
            } catch (IOException e) {
                if (!closed) {
                    close("控制通道中断：" + brief(e), ST_ERROR);
                }
            }
        }

        /** 手机息屏时，注入的触摸/按键会被系统当成"唤醒手势"丢掉，所以先发一个只会亮屏的唤醒键。 */
        private void wakeIfNeeded() {
            long now = System.currentTimeMillis();
            if (now - lastWake < 15000) {
                return;
            }
            lastWake = now;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Runtime.getRuntime().exec(new String[]{"input", "keyevent", "224"}).waitFor();
                    } catch (Throwable ignored) {
                    }
                }
            }, "relay-wake").start();
        }

        void injectTouch(int action, float u, float v) {
            int w = curW;
            int h = curH;
            if (w <= 0 || h <= 0 || ctl == null) {
                return;
            }
            if (u < 0f) {
                u = 0f;
            }
            if (u > 1f) {
                u = 1f;
            }
            if (v < 0f) {
                v = 0f;
            }
            if (v > 1f) {
                v = 1f;
            }
            int x = Math.round(u * (w - 1));
            int y = Math.round(v * (h - 1));
            if (action == 0) {
                wakeIfNeeded();
            }
            float pressure = action == 1 || action == 3 ? 0f : 1f;
            writeCtl(Ctl.touch(action, Ctl.POINTER_GENERIC_FINGER, x, y, w, h, pressure));
        }

        void injectKey(int action, int keycode, int repeat) {
            if (ctl == null) {
                return;
            }
            if (action == 0) {
                wakeIfNeeded();
            }
            writeCtl(Ctl.key(action, keycode, repeat, 0));
        }

        void pasteText(String text) {
            wakeIfNeeded();
            writeCtl(Ctl.setClipboard(text, true));
        }

        void switchApp(String p, String l, boolean fs) {
            label = l;
            wakeIfNeeded();
            writeCtl(Ctl.startApp((fs ? "+" : "") + p));
            sendTitle(l);
        }

        void requestKeyframe() {
            long now = System.currentTimeMillis();
            if (now - lastKeyReq < 2500) {
                return;
            }
            lastKeyReq = now;
            writeCtl(Ctl.resetVideo());
        }

        // ------------------------------------------------ 关闭

        void close(String why, int st) {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
            }
            log("close: " + why);
            Viewer t = tv;
            if (t != null && !t.closed) {
                try {
                    Proto.writeMsg(t.out, Proto.T_STOP, null);
                } catch (Throwable ignored) {
                }
            }
            for (Viewer v : viewers) {
                v.close();
            }
            closeSock(vSock);
            closeSock(aSock);
            closeSock(cSock);
            try {
                if (listen != null) {
                    listen.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (previewServer != null) {
                    previewServer.close();
                }
            } catch (Throwable ignored) {
            }
            killProc();
            synchronized (lock) {
                if (session == this) {
                    session = null;
                }
            }
            if (st >= 0) {
                setState(st, why);
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException ignored) {
                    }
                    killStale(scidHex);
                }
            }, "relay-cleanup").start();
        }

        // ------------------------------------------------ 观众（电视 / 本机预览）

        private final class Viewer {
            final Socket sock;
            final OutputStream out;
            final DataInputStream in;
            final boolean isTv;
            final LinkedBlockingQueue<Wire> q = new LinkedBlockingQueue<Wire>();
            volatile boolean closed;
            volatile boolean waitKey = true;

            Viewer(Socket sock, OutputStream out, boolean isTv, DataInputStream in) {
                this.sock = sock;
                this.out = out;
                this.isTv = isTv;
                this.in = in;
            }

            void start() {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        writeLoop();
                    }
                }, "viewer-write").start();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        readLoop();
                    }
                }, "viewer-read").start();
            }

            void send(Wire w) {
                if (closed) {
                    return;
                }
                if (w.kind == Wire.VIDEO) {
                    if (waitKey) {
                        if (!w.key) {
                            return;
                        }
                        waitKey = false;
                    }
                    if (q.size() > 100) {
                        // 积压过多（网络慢）：丢掉积压，从下一个关键帧重新开始，避免延迟越拖越大
                        q.clear();
                        byte[] sw = lastSessionWire;
                        byte[] cw = lastConfigWire;
                        if (sw != null) {
                            q.offer(new Wire(Wire.CTRL, sw, false));
                        }
                        if (cw != null) {
                            q.offer(new Wire(Wire.CTRL, cw, false));
                        }
                        if (!w.key) {
                            waitKey = true;
                            return;
                        }
                    }
                } else if (w.kind == Wire.AUDIO) {
                    if (!isTv || q.size() > 200) {
                        return;
                    }
                }
                q.offer(w);
            }

            private void writeLoop() {
                try {
                    while (!closed) {
                        Wire w = q.poll(3000, TimeUnit.MILLISECONDS);
                        if (closed) {
                            break;
                        }
                        if (w == null) {
                            if (isTv) {
                                Proto.writeMsg(out, Proto.T_PING, null); // 心跳，电视 15 秒收不到就当断线
                            }
                            continue;
                        }
                        synchronized (out) {
                            out.write(w.data);
                            out.flush();
                        }
                    }
                } catch (Throwable t) {
                    // 写失败 = 连接断了
                }
                dropped();
            }

            private void readLoop() {
                try {
                    int[] t = new int[1];
                    while (!closed) {
                        byte[] m = Proto.readMsg(in, t);
                        if (!isTv) {
                            continue;
                        }
                        if (t[0] == Proto.T_KEY && m.length >= 9) {
                            injectKey(m[0] & 0xff, Proto.i32(m, 1), Proto.i32(m, 5));
                        } else if (t[0] == Proto.T_NEED_KEYFRAME) {
                            requestKeyframe();
                        }
                    }
                } catch (Throwable t) {
                    // 读失败 = 连接断了
                }
                dropped();
            }

            private void dropped() {
                if (closed) {
                    return;
                }
                close();
                viewers.remove(this);
                if (isTv) {
                    Session.this.close("电视端已断开", ST_IDLE);
                }
            }

            void close() {
                closed = true;
                try {
                    sock.close();
                } catch (IOException ignored) {
                }
                q.offer(new Wire(Wire.CTRL, new byte[0], false));
            }
        }
    }
}
