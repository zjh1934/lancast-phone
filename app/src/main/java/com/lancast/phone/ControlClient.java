package com.lancast.phone;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public class ControlClient {
    interface Callback {
        void onMessage(JSONObject j);
        void onGone();
    }

    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private Socket socket;
    private PrintWriter writer;
    private volatile boolean on;
    private Thread reader;

    public boolean connect(String host, Callback cb) {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, Protocol.CONTROL_PORT), 5000);
            socket.setTcpNoDelay(true);
            writer = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            on = true;
            reader = new Thread(() -> {
                try {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while (on && (line = br.readLine()) != null) {
                        queue.offer(line);
                        try { cb.onMessage(new JSONObject(line)); } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {
                } finally {
                    on = false;
                    cb.onGone();
                }
            }, "lancast-control-client");
            reader.setDaemon(true);
            reader.start();
            return true;
        } catch (Exception e) { return false; }
    }

    public synchronized boolean send(JSONObject j) {
        PrintWriter w = writer;
        if (w == null) return false;
        w.println(j.toString());
        return !w.checkError();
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
        socket = null; writer = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        if (reader != null) reader.interrupt();
        queue.clear();
    }
}
