package com.lancast.phone;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 用 UDP 广播在局域网里发现电视端。 */
final class Discovery {
    private Discovery() {
    }

    static final class Tv {
        String host;
        String name;
        int port = Proto.TV_PORT;
    }

    interface Callback {
        void onResult(List<Tv> list);
    }

    static void scan(final Context c, final Callback cb) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                cb.onResult(doScan(c.getApplicationContext()));
            }
        }, "tv-discovery").start();
    }

    private static List<Tv> doScan(Context c) {
        Map<String, Tv> found = new LinkedHashMap<String, Tv>();
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            byte[] req = Proto.DISCOVER_REQ.getBytes("UTF-8");
            List<InetAddress> targets = broadcastTargets(c);
            long end = System.currentTimeMillis() + 2000;
            long nextSend = 0;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < end) {
                long now = System.currentTimeMillis();
                if (now >= nextSend) {
                    for (InetAddress a : targets) {
                        try {
                            ds.send(new DatagramPacket(req, req.length, a, Proto.DISCOVERY_PORT));
                        } catch (IOException ignored) {
                        }
                    }
                    nextSend = now + 500;
                }
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    String[] parts = s.split("\\|");
                    if (parts.length >= 3 && Proto.DISCOVER_RESP.equals(parts[0])) {
                        Tv t = new Tv();
                        t.host = p.getAddress().getHostAddress();
                        t.name = parts[1];
                        t.port = Integer.parseInt(parts[2].trim());
                        found.put(t.host, t);
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (ds != null) {
                ds.close();
            }
        }
        return new ArrayList<Tv>(found.values());
    }

    private static List<InetAddress> broadcastTargets(Context c) {
        List<InetAddress> l = new ArrayList<InetAddress>();
        try {
            WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
            DhcpInfo d = wm != null ? wm.getDhcpInfo() : null;
            if (d != null && d.ipAddress != 0 && d.netmask != 0) {
                int bc = (d.ipAddress & d.netmask) | ~d.netmask;
                byte[] q = new byte[]{(byte) (bc & 0xff), (byte) ((bc >> 8) & 0xff), (byte) ((bc >> 16) & 0xff),
                        (byte) ((bc >> 24) & 0xff)};
                l.add(InetAddress.getByAddress(q));
            }
        } catch (Throwable ignored) {
        }
        try {
            l.add(InetAddress.getByName("255.255.255.255"));
        } catch (Throwable ignored) {
        }
        return l;
    }
}
