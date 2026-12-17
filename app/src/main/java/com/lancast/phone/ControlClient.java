package com.lancast.phone;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 控制通道（手机→电视）。
 * v1：一行一个 JSON。v2：与电视协商成功后改用 scrcpy 风格二进制控制消息
 * （ControlMessage），电视→手机方向仍回 JSON 行，读循环不变。
 *
 * 断线管理对齐 scrcpy DesktopConnection / Controller 的接收循环：onGone 只报告一次，
 * 由调用方决定是否自动重连；不在这里静默吞掉连接错误。
 */
public class ControlClient {
    interface Callback {
        void onMessage(JSONObject j);
        void onGone();
    }

    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private Socket socket;
    private OutputStream out;
    private volatile boolean on;
    private volatile boolean binary;
    private Thread reader;
    private String host;
    private Callback cb;

    public boolean connect(String host, Callback cb) {
        this.host = host;
        this.cb = cb;
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, Protocol.CONTROL_PORT), 5000);
            socket.setTcpNoDelay(true);
            out = socket.getOutputStream();
            on = true;
            reader = new Thread(() -> {
                try {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while (on && (line = br.readLine()) != null) {
                        queue.offer(line);
                        try {
                            JSONObject j = new JSONObject(line);
                            RuntimeLog.d("CTRL", "收到 " + j.optString("cmd", "?")
                                    + " (" + line.length() + " 字节)");
                            cb.onMessage(j);
                        } catch (Exception e) {
                            RuntimeLog.w("CTRL", "回复不是合法 JSON: " + line.substring(0, Math.min(80, line.length())));
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    RuntimeLog.i("CTRL", "控制读循环结束");
                    on = false;
                    cb.onGone();
                }
            }, "lancast-control-client");
            reader.setDaemon(true);
            reader.start();
            RuntimeLog.i("CTRL", "控制客户端已连接 " + host + ":" + Protocol.CONTROL_PORT);
            return true;
        } catch (Exception e) {
            RuntimeLog.e("CTRL", "控制连接失败 " + host + ": " + e);
            return false;
        }
    }

    public void setBinary(boolean b) { binary = b; }
    public boolean isBinary() { return binary; }
    public boolean isConnected() { return on && socket != null && socket.isConnected() && !socket.isClosed(); }
    public String host() { return host; }
    public Callback callback() { return cb; }

    public synchronized boolean send(JSONObject j) {
        String line = j.toString();
        try {
            if (binary) {
                byte[] f = toFrame(j);
                if (f != null) {
                    out.write(f);
                    out.flush();
                    return true;
                }
            }
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (Exception e) {
            RuntimeLog.e("CTRL", "发送失败 cmd=" + j.optString("cmd", "?") + ": " + e);
            return false;
        }
    }

    /** v2 命令 → 二进制帧；未覆盖的 cmd 仍回退 JSON 行，保证前向兼容。 */
    private static byte[] toFrame(JSONObject j) {
        String cmd = j.optString("cmd", "");
        switch (cmd) {
            case "hello": return ControlMessage.hello(j.optInt("v", Protocol.VERSION), j.optString("code", ""));
            case "start": return ControlMessage.start(j.optInt("w", 1280), j.optInt("h", 720),
                    j.optInt("fps", 30), j.optBoolean("audio", false),
                    j.optString("pkg", ""), j.optString("label", ""));
            case "switch": return ControlMessage.switchTo(j.optString("pkg", ""), j.optString("label", ""));
            case "get_logs": return ControlMessage.simple(ControlMessage.TYPE_GET_LOGS);
            case "stop": return ControlMessage.simple(ControlMessage.TYPE_STOP);
            case "ping": return ControlMessage.simple(ControlMessage.TYPE_PING);
            default: return null;
        }
    }

    /** 等待指定 cmd 的回复，其它消息先存起来再放回队列 */
    public JSONObject waitFor(String cmd, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        List<String> skipped = new ArrayList<>();
        try {
            while (System.currentTimeMillis() < end) {
                String line = queue.poll(200, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                try {
                    JSONObject j = new JSONObject(line);
                    if (cmd.equals(j.optString("cmd")) || "error".equals(j.optString("cmd"))) return j;
                    skipped.add(line);
                } catch (Exception ignored) {}
            }
        } catch (InterruptedException ignored) {
        } finally { queue.addAll(skipped); }
        return null;
    }

    public void close() {
        on = false;
        Socket s = socket;
        socket = null; out = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        if (reader != null) reader.interrupt();
        queue.clear();
    }
}
