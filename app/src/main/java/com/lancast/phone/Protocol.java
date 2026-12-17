package com.lancast.phone;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** 两端共用的线路协议，两份文件保持一致。 */
public final class Protocol {
    private Protocol() {}

    public static final int DISCOVERY_PORT = 47831;   // TV -> 局域网 UDP 广播
    public static final int CONTROL_PORT  = 47832;   // 手机 -> 电视，JSON 行
    public static final int VIDEO_PORT    = 47833;   // 手机 -> 电视，带长度前缀的视频/音频帧
    public static final String NSD_TYPE   = "_lancast._tcp.";
    public static final String SERVICE_NAME = "LanCast";
    public static final String MAGIC      = "LANCAST";
    public static final int VERSION      = 3; // 1=纯 JSON 控制；2=二进制控制消息 + 心跳 + 版本协商；3=日志回传通道

    public static final byte T_CONFIG       = 0; // H.264 SPS/PPS
    public static final byte T_FRAME        = 1;
    public static final byte T_KEYFRAME     = 2;
    public static final byte T_AUDIO_CONFIG = 3; // AAC csd-0
    public static final byte T_AUDIO_FRAME  = 4;
    public static final byte T_EOS          = 5;
    public static final byte T_HEARTBEAT    = 6; // 空闲保活，电视端据此判 watchdog

    public static final int MAX_FRAME = 4 * 1024 * 1024;

    public static final class Frame {
        public final byte type;
        public final byte[] data;
        public Frame(byte type, byte[] data) { this.type = type; this.data = data; }
    }

    /** [4字节大端长度][1字节类型][负载] */
    public static void writeFrame(OutputStream out, byte type, byte[] buf, int off, int len)
            throws IOException {
        byte[] head = new byte[5];
        head[0] = (byte) (len >>> 24);
        head[1] = (byte) (len >>> 16);
        head[2] = (byte) (len >>> 8);
        head[3] = (byte) len;
        head[4] = type;
        synchronized (out) {
            out.write(head);
            if (len > 0) out.write(buf, off, len);
            out.flush();
        }
    }

    public static Frame readFrame(InputStream in) throws IOException {
        byte[] head = new byte[5];
        if (!readFully(in, head, 0, 5)) return null;
        int n = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
        byte type = head[4];
        if (n < 0 || n > MAX_FRAME) throw new IOException("非法帧长度 " + n);
        byte[] data = new byte[n];
        if (!readFully(in, data, 0, n)) return null;
        return new Frame(type, data);
    }

    private static boolean readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int c = in.read(b, off + done, len - done);
            if (c < 0) return false;
            done += c;
        }
        return true;
    }

    public static String announce(String name, String ip, String code) {
        return MAGIC + "|" + VERSION + "|" + esc(name) + "|" + ip + "|" + code + "|" + CONTROL_PORT;
    }

    public static String[] parseAnnounce(String s) {
        if (s == null || !s.startsWith(MAGIC + "|")) return null;
        String[] p = s.split("\\|", -1);
        return p.length >= 6 ? p : null;
    }

    public static String esc(String s) {
        return s == null ? "" : s.replace("|", " ").replace("\n", " ");
    }
}
