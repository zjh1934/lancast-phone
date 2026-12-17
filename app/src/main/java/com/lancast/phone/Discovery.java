package com.lancast.phone;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** 手机端被动发现：UDP 广播监听 + NSD/mDNS 双保险，自动带出电视名、IP、配对码 */
public class Discovery {
    private static final String TAG = "LanCast/Find";
    public interface Callback { void onTv(String name, String ip, String code); }

    private final Context ctx;
    private final Callback cb;
    private volatile boolean on;
    private DatagramSocket sock;
    private Thread rx;
    private WifiManager.MulticastLock lock;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;

    public Discovery(Context c, Callback cb) {
        ctx = c.getApplicationContext();
        this.cb = cb;
    }

    public void start() {
        if (on) return;
        on = true;
        try {
            WifiManager w = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (w != null) {
                lock = w.createMulticastLock("lancast");
                lock.setReferenceCounted(true);
                lock.acquire();
            }
        } catch (Throwable ignored) {}
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(Protocol.DISCOVERY_PORT));
            sock.setSoTimeout(1500);
        } catch (Exception e) { sock = null; }

        rx = new Thread(() -> {
            byte[] buf = new byte[1024];
            while (on) {
                try {
                    if (sock == null) { Thread.sleep(1200); continue; }
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    String[] a = Protocol.parseAnnounce(s);
                    if (a != null) {
                        String ip = a[3];
                        if ("0.0.0.0".equals(ip)) ip = p.getAddress().getHostAddress();
                        RuntimeLog.d("DISCOVER", "UDP 发现电视 " + a[2] + " @ " + ip
                                + " code=" + RuntimeLog.redact(a[4]));
                        cb.onTv(a[2], ip, a[4]);
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Exception e) { if (on) try { Thread.sleep(400); } catch (Exception ignored) {} }
            }
        }, "lancast-discover");
        rx.setDaemon(true);
        rx.start();
        startNsd();
    }

    private void startNsd() {
        try {
            nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            disc = new NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String t) {}
                public void onServiceFound(NsdServiceInfo i) { resolve(i); }
                public void onServiceLost(NsdServiceInfo i) {}
                public void onDiscoveryStopped(String t) {}
                public void onStartDiscoveryFailed(String t, int c) {}
                public void onStopDiscoveryFailed(String t, int c) {}
                public void onDiscoveryFailed(String t, int c) {}
            };
            nsd.discoverServices(Protocol.NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Throwable t) { Log.w(TAG, "NSD 不可用", t); }
    }

    private void resolve(NsdServiceInfo i) {
        try {
            nsd.resolveService(i, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo info, int code) {}
                public void onServiceResolved(NsdServiceInfo info) {
                    String name = info.getServiceName();
                    String code = "";
                    int k = name.lastIndexOf('-');
                    if (k >= 0) {
                        code = name.substring(k + 1);
                        name = name.substring(0, k);
                    }
                    if (info.getHost() != null) {
                        RuntimeLog.d("DISCOVER", "NSD 发现电视 " + name + " @ "
                                + info.getHost().getHostAddress());
                        cb.onTv(name, info.getHost().getHostAddress(), code);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    public void stop() {
        on = false;
        if (rx != null) rx.interrupt();
        if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
        sock = null;
        try { if (nsd != null && disc != null) nsd.stopServiceDiscovery(disc); } catch (Throwable ignored) {}
        try { if (lock != null && lock.isHeld()) lock.release(); } catch (Throwable ignored) {}
    }
}
