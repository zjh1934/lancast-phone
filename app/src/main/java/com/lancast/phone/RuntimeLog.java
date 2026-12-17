package com.lancast.phone;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 运行时日志（找 bug 用）。
 *
 * 设计来源：
 * - scrcpy `server/.../Ln.java`：Level 分级 + threshold，同时写 Android logger 与自建输出
 * - Android Developers「日志信息泄露」：需要详细日志时"使用内部存储并直接管理你自己的日志"，
 *   不要把全部内容写进公共 logcat 缓冲区；导出前做脱敏
 * - logcat 环形缓冲区思路：内存保留最近 N 行供快速回传，磁盘按大小轮转避免撑爆盒子
 *
 * 一条日志 = 时间戳 | 级别/标签 | pid/tid | 消息。启动时写 HEADER 记录设备与版本上下文，
 * 这样导出一份文件就能回答"哪端、哪版、什么机器、怎么跑的"。
 */
public final class RuntimeLog {
    public static final String TAG = "LanCast";
    private static final String DIR = "logs";
    private static final String MAIN = "runtime.log";
    private static final String PREV = "runtime.1.log";
    private static final long FILE_LIMIT = 256 * 1024;
    private static final int MEM_LINES = 4000;
    private static final int CHUNK = 16 * 1024;
    private static final int SNAPSHOT_LIMIT = 240 * 1024;

    private enum Level { D, I, W, E }

    private static final RuntimeLog I = new RuntimeLog();
    private final Deque<String> mem = new ArrayDeque<>();
    private final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.CHINA);
    private Context app;
    private File dir, main, prev;
    private String header;
    private Thread.UncaughtExceptionHandler oldHandler;

    private RuntimeLog() {}

    public static void init(Context c) {
        I.init0(c.getApplicationContext());
    }

    private synchronized void init0(Context c) {
        if (app != null) return;
        app = c;
        fmt.setTimeZone(TimeZone.getDefault());
        dir = new File(c.getFilesDir(), DIR);
        if (!dir.exists() && !dir.mkdirs()) dir = c.getFilesDir();
        main = new File(dir, MAIN);
        prev = new File(dir, PREV);
        StringBuilder h = new StringBuilder();
        h.append("=== LanCast 运行时日志 ===\n");
        h.append("端: 手机控制端 (com.lancast.phone)\n");
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            h.append("版本: ").append(pi.versionName).append(" (versionCode ").append(pi.versionCode).append(")\n");
        } catch (Exception ignored) {}
        h.append("协议: v").append(Protocol.VERSION).append("\n");
        h.append("设备: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" / ").append(Build.PRODUCT).append("\n");
        h.append("系统: Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        h.append("ABI: ").append(Build.SUPPORTED_ABIS == null ? "?" : join(Build.SUPPORTED_ABIS)).append("\n");
        h.append("进程: pid=").append(android.os.Process.myPid()).append("\n");
        h.append("时区: ").append(TimeZone.getDefault().getID()).append("\n");
        h.append("====\n");
        header = h.toString();
        writeRaw(header);
        // 崩溃钩子：把未捕获异常也落到文件，再交回系统默认处理（找 bug 最值钱的一行）
        oldHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            e("CRASH", "线程 " + t.getName() + " 未捕获异常: " + Log.getStackTraceString(e));
            flush();
            if (oldHandler != null) oldHandler.uncaughtException(t, e);
        });
        i("START", "应用进程启动，日志组件就绪");
    }

    private static String join(String[] a) {
        StringBuilder s = new StringBuilder();
        for (String x : a) { if (s.length() > 0) s.append(","); s.append(x); }
        return s.toString();
    }

    public static void d(String tag, String m) { I.log(Level.D, tag, m); }
    public static void i(String tag, String m) { I.log(Level.I, tag, m); }
    public static void w(String tag, String m) { I.log(Level.W, tag, m); }
    public static void e(String tag, String m) { I.log(Level.E, tag, m); }

    /** 供控制命令、状态迁移等"必须留下痕迹"的关键事件；等同 I 级但语义更明确。 */
    public static void event(String tag, String m) { I.log(Level.I, tag, m); }

    private synchronized void log(Level lv, String tag, String m) {
        if (m == null) m = "";
        // 脱敏：6 位配对码不在日志里明文出现（导出会离开设备）
        String msg = redact(m);
        String line = fmt.format(new java.util.Date()) + " " + lv.name() + "/"
                + tag + " [" + android.os.Process.myPid() + "/" + android.os.Process.myTid()
                + "] " + msg.replace('\n', '⏎').replace('\r', ' ');
        switch (lv) {
            case D: Log.d(TAG, tag + ": " + msg); break;
            case I: Log.i(TAG, tag + ": " + msg); break;
            case W: Log.w(TAG, tag + ": " + msg); break;
            case E: Log.e(TAG, tag + ": " + msg); break;
        }
        mem.addLast(line);
        while (mem.size() > MEM_LINES) mem.removeFirst();
        writeRaw(line + "\n");
    }

    /**
     * 只掩码"配对码上下文"里的 6 位数字。
     * 1.7 的全局正则把任何 6 位数字都糊成 ****，连导出文件名 20261217_165148
     * 都变成 16****.txt、时间戳与端口也遭误伤（排错反而缺信息）。这里按上下文精确匹配。
     * IP / 包名 / 端口 / 尺寸 / 错误栈保留，排错需要。
     */
    public static String redact(String s) {
        if (s == null) return "";
        String out = s.replaceAll(
                "(?i)(\\bcode\\b|配对码|配对)\\s*[=:：]\\s*\"?(\\d{2})\\d{4}",
                "$1=$2****");
        out = out.replaceAll("(?i)(\"code\"\\s*:\\s*\")(\\d{2})\\d{4}", "$1$2****");
        return out;
    }

    private void writeRaw(String s) {
        if (main == null) return;
        try {
            if (main.exists() && main.length() + s.length() > FILE_LIMIT) rotate();
            try (FileWriter w = new FileWriter(main, true)) { w.write(s); }
        } catch (IOException ignored) {}
    }

    private void rotate() {
        try {
            if (prev.exists() && !prev.delete()) return;
            if (main.exists() && !main.renameTo(prev)) return;
        } catch (Exception ignored) {}
    }

    public static void flush() { /* FileWriter 每次 writeRaw 即落盘，这里只为语义完整 */ }

    /** 内存最近日志，供分块回传；返回按 chunk 大小切好的字符串列表。 */
    public static synchronized List<String> chunks() {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int budget = SNAPSHOT_LIMIT;
        for (String line : I.mem) {
            String one = line + "\n";
            if (sb.length() + one.length() > budget) break;
            if (sb.length() + one.length() > CHUNK) {
                out.add(sb.toString());
                sb.setLength(0);
            }
            sb.append(one);
        }
        if (sb.length() > 0) out.add(sb.toString());
        if (out.isEmpty()) out.add("(日志为空)\n");
        return out;
    }

    public static synchronized int lineCount() { return I.mem.size(); }

    /** 导出用：设备头 + 轮转文件(旧→新) + 内存里尚未落盘的尾部，去重由调用方容忍。 */
    public static synchronized String export() {
        StringBuilder s = new StringBuilder();
        // 磁盘日志里已含每次进程启动写下的 HEADER，不再额外拼一份（1.7 曾重复）
        s.append("--- 磁盘日志（旧→新；每个 === HEADER === 是一次应用进程启动）---\n");
        appendFile(s, I.prev);
        appendFile(s, I.main);
        return s.toString();
    }

    private static void appendFile(StringBuilder s, File f) {
        if (f == null || !f.exists()) return;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) s.append(line).append('\n');
        } catch (IOException e) { s.append("(读取 ").append(f.getName()).append(" 失败)\n"); }
    }

    /** 手机端保存电视回传日志（覆盖上次回传），并把摘要写进自身日志。 */
    public static synchronized boolean saveTvLog(Context c, String text, int blocks, int total) {
        try {
            File f = tvFile(c);
            try (FileWriter w = new FileWriter(f, false)) { w.write(text == null ? "" : text); }
            i("TVLOG", "已保存电视日志: 块 " + blocks + "/" + total
                    + ", 字节 " + (text == null ? 0 : text.length()));
            return true;
        } catch (Exception e) {
            e("TVLOG", "保存电视日志失败: " + e);
            return false;
        }
    }

    public static File tvFile(Context c) {
        File d = new File(c.getFilesDir(), DIR);
        if (!d.exists() && !d.mkdirs()) d = c.getFilesDir();
        return new File(d, "tv_runtime.log");
    }

    public static String tvLog(Context c) {
        StringBuilder s = new StringBuilder();
        appendFile(s, tvFile(c));
        return s.toString();
    }

    public static synchronized void clear(Context c) {
        I.mem.clear();
        File d = new File(c.getFilesDir(), DIR);
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) if (f.getName().endsWith(".log")) f.delete();
        I.writeRaw(I.header == null ? "" : I.header);
        i("START", "日志已由用户清空");
    }
}
