package com.lancast.phone;

import java.nio.charset.StandardCharsets;

/**
 * 二进制控制消息：对齐 scrcpy ControlMessage / ControlMessageReader 的「type + 大端字段」骨架，
 * 不照抄它的内部协议（scrcpy 官方声明内部协议随时可变，客户端必须版本匹配）。
 *
 * 线路帧： [ u8 type ][ u16 大端长度 ][ payload ]
 * 首字节 0x7B（'{'）保留给旧版 JSON 行，控制通道据此兼容 v1/v2。
 *
 * 设计来源（见 THIRD_PARTY.md）：
 * - scrcpy `server/.../control/ControlMessage.java` / `ControlMessageReader.java` /
 *   `app/src/control_msg.c`：类型字节 + 大端定长字段 + 字符串长度前缀 + 未知类型抛协议错
 * - scrcpy `Controller.java`：接收循环解出一条消息后按 type 派发到 Device 的具体方法
 * - scrcpy `DesktopConnection.java`：控制 socket 与视频/音频 socket 分离、全双工
 */
public final class ControlMessage {
    private ControlMessage() {}

    public static final byte TYPE_INJECT_KEYCODE = 0;
    public static final byte TYPE_INJECT_TOUCH = 1;
    public static final byte TYPE_BACK_OR_SCREEN_ON = 2;
    public static final byte TYPE_START_APP = 3;
    public static final byte TYPE_SET_DISPLAY_POWER = 4;
    public static final byte TYPE_RESET_VIDEO = 5;
    public static final byte TYPE_GET_STATUS = 6;
    public static final byte TYPE_STATUS = 7;
    public static final byte TYPE_HELLO = 8;
    public static final byte TYPE_START = 9;
    public static final byte TYPE_SWITCH = 10;
    public static final byte TYPE_STOP = 11;
    public static final byte TYPE_PING = 12;
    public static final byte TYPE_READY = 13;
    public static final byte TYPE_ERROR = 14;
    public static final byte TYPE_GET_LOGS = 15;

    public static final byte FRAME_JSON = 0x7B; // '{'

    /** 解码后转等价 JSON，交给既有 onCommand/handle 分支派发（scrcpy Controller 的派发思路）。 */
    public static String toJson(byte type, byte[] d) {
        try {
            Decoded m = new Decoded(type, d);
            switch (type) {
                case TYPE_HELLO: {
                    int v = m.u8(0), n = m.u16(1);
                    return "{\"cmd\":\"hello\",\"code\":\"" + esc(m.text(3, n))
                            + "\",\"v\":" + v + ",\"bin\":true}";
                }
                case TYPE_START: {
                    int w = m.i32(0), h = m.i32(4), fps = m.u8(8), audio = m.u8(9);
                    int pn = m.u16(10);
                    String pkg = m.text(12, pn);
                    int lo = 12 + pn, ln = m.u16(lo);
                    String label = m.text(lo + 2, ln);
                    return "{\"cmd\":\"start\",\"w\":" + w + ",\"h\":" + h
                            + ",\"fps\":" + fps + ",\"codec\":\"avc\",\"audio\":"
                            + (audio != 0) + ",\"pkg\":\"" + esc(pkg)
                            + "\",\"label\":\"" + esc(label) + "\"}";
                }
                case TYPE_SWITCH: {
                    int pn = m.u16(0);
                    String pkg = m.text(2, pn);
                    int lo = 2 + pn, ln = m.u16(lo);
                    return "{\"cmd\":\"switch\",\"pkg\":\"" + esc(pkg)
                            + "\",\"label\":\"" + esc(m.text(lo + 2, ln)) + "\"}";
                }
                case TYPE_GET_LOGS: return "{\"cmd\":\"get_logs\"}";
                case TYPE_STOP: return "{\"cmd\":\"stop\"}";
                case TYPE_PING: return "{\"cmd\":\"ping\"}";
                case TYPE_RESET_VIDEO: return "{\"cmd\":\"reset_video\"}";
                case TYPE_START_APP: {
                    int n = m.u16(0);
                    return "{\"cmd\":\"start_app\",\"component\":\"" + esc(m.text(2, n)) + "\"}";
                }
                case TYPE_INJECT_KEYCODE:
                    return "{\"cmd\":\"key\",\"action\":" + m.u8(0)
                            + ",\"key\":" + m.i32(1) + "}";
                case TYPE_INJECT_TOUCH:
                    // action(u8) pointerId(i64) x(i32) y(i32) w(u16) h(u16) pressure(u16) buttons(i32)
                    return "{\"cmd\":\"touch\",\"action\":" + m.u8(0)
                            + ",\"x\":" + m.i32(9) + ",\"y\":" + m.i32(13)
                            + ",\"w\":" + m.u16(17) + ",\"h\":" + m.u16(19) + "}";
                default: return "{\"cmd\":\"error\",\"msg\":\"未知二进制控制消息 " + (type & 0xff) + "\"}";
            }
        } catch (Exception e) {
            return "{\"cmd\":\"error\",\"msg\":\"控制消息解析失败\"}";
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ");
    }

    /** 定长 11 字节：action(u8) keycode(i32) repeat(i32) metaState(i32)，对齐 control_msg.c */
    public static byte[] injectKeycode(int action, int keycode, int repeat, int metaState) {
        byte[] p = new byte[13];
        p[0] = (byte) action;
        put32(p, 1, keycode); put32(p, 5, repeat); put32(p, 9, metaState);
        return frame(TYPE_INJECT_KEYCODE, p, p.length);
    }

    /** 触摸：action(u8) pointerId(i64) x(i32) y(i32) w(u16) h(u16) pressure(u16) buttons(i32) */
    public static byte[] injectTouch(int action, long pointerId, int x, int y,
                                     int width, int height, int pressure, int buttons) {
        byte[] p = new byte[31];
        p[0] = (byte) action;
        put64(p, 1, pointerId);
        put32(p, 9, x); put32(p, 13, y);
        put16(p, 17, width); put16(p, 19, height); put16(p, 21, pressure);
        put32(p, 23, buttons);
        put32(p, 27, 0); // actionButton 保留位
        return frame(TYPE_INJECT_TOUCH, p, p.length);
    }

    public static byte[] startApp(String component) {
        byte[] s = component.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[2 + s.length];
        put16(p, 0, s.length);
        System.arraycopy(s, 0, p, 2, s.length);
        return frame(TYPE_START_APP, p, p.length);
    }

    public static byte[] simple(byte type) { return frame(type, new byte[0], 0); }

    /** 状态回报：u8 版本 + u16 长度 + UTF-8 文本 */
    public static byte[] status(int version, String text) {
        byte[] s = text.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[3 + s.length];
        p[0] = (byte) version; put16(p, 1, s.length);
        System.arraycopy(s, 0, p, 3, s.length);
        return frame(TYPE_STATUS, p, p.length);
    }

    public static byte[] hello(int version, String code) {
        byte[] s = code.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[3 + s.length];
        p[0] = (byte) version; put16(p, 1, s.length);
        System.arraycopy(s, 0, p, 3, s.length);
        return frame(TYPE_HELLO, p, p.length);
    }

    public static byte[] start(int w, int h, int fps, boolean audio, String pkg, String label) {
        byte[] pb = pkg.getBytes(StandardCharsets.UTF_8);
        byte[] lb = label.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[12 + pb.length + 2 + lb.length];
        put32(p, 0, w); put32(p, 4, h);
        p[8] = (byte) fps; p[9] = (byte) (audio ? 1 : 0);
        put16(p, 10, pb.length);
        System.arraycopy(pb, 0, p, 12, pb.length);
        int lo = 12 + pb.length;
        put16(p, lo, lb.length);
        System.arraycopy(lb, 0, p, lo + 2, lb.length);
        return frame(TYPE_START, p, p.length);
    }

    public static byte[] switchTo(String pkg, String label) {
        byte[] pb = pkg.getBytes(StandardCharsets.UTF_8);
        byte[] lb = label.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[2 + pb.length + 2 + lb.length];
        put16(p, 0, pb.length);
        System.arraycopy(pb, 0, p, 2, pb.length);
        int lo = 2 + pb.length;
        put16(p, lo, lb.length);
        System.arraycopy(lb, 0, p, lo + 2, lb.length);
        return frame(TYPE_SWITCH, p, p.length);
    }

    public static byte[] frame(byte type, byte[] payload, int len) {
        byte[] out = new byte[3 + len];
        out[0] = type;
        put16(out, 1, len);
        if (len > 0) System.arraycopy(payload, 0, out, 3, len);
        return out;
    }

    public static final class Decoded {
        public final byte type;
        public final byte[] data;
        public Decoded(byte t, byte[] d) { type = t; data = d; }
        public int i32(int off) {
            return ((data[off] & 0xff) << 24) | ((data[off + 1] & 0xff) << 16)
                    | ((data[off + 2] & 0xff) << 8) | (data[off + 3] & 0xff);
        }
        public int u16(int off) { return ((data[off] & 0xff) << 8) | (data[off + 1] & 0xff); }
        public int u8(int off) { return data[off] & 0xff; }
        public long i64(int off) {
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (data[off + i] & 0xffL);
            return v;
        }
        public String text(int off, int len) {
            return new String(data, off, len, StandardCharsets.UTF_8);
        }
    }

    private static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 8); b[o + 1] = (byte) v;
    }
    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24); b[o + 1] = (byte) (v >>> 16);
        b[o + 2] = (byte) (v >>> 8); b[o + 3] = (byte) v;
    }
    private static void put64(byte[] b, int o, long v) {
        for (int i = 0; i < 8; i++) b[o + i] = (byte) (v >>> (56 - 8 * i));
    }
}
