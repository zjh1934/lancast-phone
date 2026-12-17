package com.lancast.tv;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.util.List;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 控制通道：v1 是一行一个 JSON；v2 起手机→电视方向用 scrcpy 风格的二进制控制消息，
 * 电视→手机仍回 JSON 行。首字节 0x7B('{') 判别 JSON，其余按 [u8 type][u16 len][payload] 读。
 *
 * 版本协商在 hello：手机声明 v=2，电视回 status 带 v=2，之后手机才切二进制。
 * 老电视端不认 v 字段时手机保持 JSON，链路不破坏。
 *
 * 设计来源：scrcpy DesktopConnection（控制 socket 与视频/音频 socket 分离、全双工）、
 * ControlMessageReader（按 type 逐条解码，未知类型即协议错）、Controller（解码后派发）。
 */
class ControlServer {
    private static final String TAG = "LanCast/Ctrl";

    interface Callback {
        String onCommand(String line);
        void onPhoneGone();
        /** hello 配对成功后触发：电视端主动把本机日志推给手机，不必用户找按钮。 */
        void onHelloOk();
    }

    private final Callback cb;
    private volatile boolean on;
    private ServerSocket server;
    private Socket phone;
    private PrintWriter writer;
    private Thread acceptThread;

    ControlServer(Callback cb) { this.cb = cb; }

    void start() {
        if (on) return;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new java.net.InetSocketAddress(Protocol.CONTROL_PORT));
        } catch (Exception e) {
            Log.e(TAG, "控制端口被占用", e);
            RuntimeLog.e("CTRL", "控制端口 " + Protocol.CONTROL_PORT + " 绑定失败: " + e);
            return;
        }
        RuntimeLog.i("CTRL", "控制 socket 开始 accept");
        on = true;
        acceptThread = new Thread(() -> {
            while (on) {
                try {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    dropPhone();
                    phone = s;
                    RuntimeLog.i("CTRL", "手机已连接 " + s.getInetAddress());
                    OutputStream os = s.getOutputStream();
                    writer = new PrintWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8), true);
                    InputStream in = s.getInputStream();
                    while (on) {
                        String line = readOne(in);
                        if (line == null) { RuntimeLog.i("CTRL", "控制流结束"); break; }
                        try {
                            String reply = cb.onCommand(line);
                            if (reply != null) send(reply);
                            if (reply != null && reply.startsWith("{\"cmd\":\"status\"")
                                    && line.contains("\"cmd\":\"hello\"")) cb.onHelloOk();
                        } catch (Exception e) {
                            Log.w(TAG, "命令处理异常", e);
                            RuntimeLog.e("CTRL", "命令处理异常: " + Log.getStackTraceString(e));
                            send("{\"cmd\":\"error\",\"msg\":\"命令处理失败\"}");
                        }
                    }
                } catch (Exception e) {
                    if (on) {
                        Log.d(TAG, "控制连接断开");
                        RuntimeLog.w("CTRL", "accept/读循环异常: " + Log.getStackTraceString(e));
                    }
                } finally {
                    dropPhone();
                    cb.onPhoneGone();
                }
            }
        }, "lancast-control");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** 首字节判别：JSON 行补回首字节后按 \n 收尾；二进制按长度精确读完再转等价 JSON。 */
    private static String readOne(InputStream in) throws Exception {
        int first = in.read();
        if (first < 0) return null;
        if (first == ControlMessage.FRAME_JSON) {
            StringBuilder sb = new StringBuilder("{");
            int c;
            while ((c = in.read()) >= 0 && c != '\n') sb.append((char) c);
            if (c < 0 && sb.length() == 1) return null;
            return sb.toString();
        }
        int h1 = in.read(), h2 = in.read();
        if (h1 < 0 || h2 < 0) return null;
        int len = (h1 << 8) | h2;
        if (len > 4096) {
            RuntimeLog.e("PROTO", "控制消息超长 " + len + "（协议错，断开本条连接）");
            throw new Exception("控制协议错：消息超长 " + len);
        }
        byte[] data = new byte[len];
        int done = 0;
        while (done < len) {
            int c = in.read(data, done, len - done);
            if (c < 0) return null;
            done += c;
        }
        String json = ControlMessage.toJson((byte) first, data);
        if (json.startsWith("{\"cmd\":\"error\""))
            RuntimeLog.e("PROTO", "未知二进制控制消息 type=" + first + " len=" + len
                    + "（对齐 scrcpy ControlProtocolException：未知类型即协议错）");
        return json;
    }

    private void dropPhone() {
        Socket s = phone;
        phone = null; writer = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    /**
     * 日志回传：一行一个 JSON，text 里的换行由 JSONObject 转义，天然不粘包；
     * 与 scrcpy DeviceMessage 在控制 socket 上复用同一条连接的思路一致。
     * 返回 false 表示中途断开，调用方会在日志里留痕。
     */
    synchronized boolean sendLogs(List<String> chunks) {
        String id = Long.toString(System.currentTimeMillis(), 36)
                + "-" + Integer.toHexString(chunks.size());
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            try {
                org.json.JSONObject j = new org.json.JSONObject()
                        .put("cmd", "log_chunk").put("id", id)
                        .put("seq", i).put("total", total).put("text", chunks.get(i));
                if (!send(j.toString())) {
                    RuntimeLog.e("LOG", "回传在第 " + i + " 块断开 (id=" + id + ")");
                    return false;
                }
            } catch (Exception e) {
                RuntimeLog.e("LOG", "构造第 " + i + " 块失败: " + e);
                return false;
            }
        }
        try {
            send(new org.json.JSONObject().put("cmd", "log_end")
                    .put("id", id).put("total", total)
                    .put("lines", RuntimeLog.lineCount()).toString());
        } catch (Exception ignored) {}
        return true;
    }

    synchronized boolean send(String json) {
        PrintWriter w = writer;
        if (w == null) return false;
        w.println(json);
        return !w.checkError();
    }

    boolean isConnected() { return writer != null; }

    void stop() {
        on = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        dropPhone();
        if (acceptThread != null) acceptThread.interrupt();
    }
}
