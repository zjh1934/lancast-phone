package com.lancast.phone;

import java.nio.charset.Charset;

/**
 * scrcpy 控制消息（客户端 → 服务端）的编码。格式取自 scrcpy 官方协议，全部大端。
 * 类型号：0 按键 / 1 文本 / 2 触摸 / 9 设置剪贴板 / 16 启动应用 / 17 重置视频(要关键帧)
 */
final class Ctl {
    private Ctl() {
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");

    static final long POINTER_GENERIC_FINGER = -2L;

    /** INJECT_KEYCODE：14 字节。action 0=按下 1=抬起。 */
    static byte[] key(int action, int keycode, int repeat, int meta) {
        byte[] b = new byte[14];
        b[0] = 0;
        b[1] = (byte) action;
        Proto.put32(b, 2, keycode);
        Proto.put32(b, 6, repeat);
        Proto.put32(b, 10, meta);
        return b;
    }

    /** INJECT_TOUCH_EVENT：32 字节。x/y 为视频像素坐标，w/h 为当前视频尺寸。 */
    static byte[] touch(int action, long pointerId, int x, int y, int w, int h, float pressure) {
        byte[] b = new byte[32];
        b[0] = 2;
        b[1] = (byte) action;
        Proto.put64(b, 2, pointerId);
        Proto.put32(b, 10, x);
        Proto.put32(b, 14, y);
        put16(b, 18, w);
        put16(b, 20, h);
        int p = Math.round(pressure * 65535f);
        if (p > 0xffff) {
            p = 0xffff;
        }
        if (p < 0) {
            p = 0;
        }
        put16(b, 22, p);
        Proto.put32(b, 24, 0); // action button
        Proto.put32(b, 28, 0); // buttons（触摸事件必须为 0）
        return b;
    }

    /** START_APP：类型 + 1 字节长度 + UTF-8 包名；包名前加 "+" 表示先强制停止再启动。 */
    static byte[] startApp(String name) {
        byte[] s = name.getBytes(UTF8);
        int n = Math.min(s.length, 255);
        byte[] b = new byte[2 + n];
        b[0] = 16;
        b[1] = (byte) n;
        System.arraycopy(s, 0, b, 2, n);
        return b;
    }

    /** SET_CLIPBOARD：设置设备剪贴板；paste=true 时服务端随后注入「粘贴」。可输入任意文字（含中文）。 */
    static byte[] setClipboard(String text, boolean paste) {
        byte[] s = text.getBytes(UTF8);
        int n = Math.min(s.length, 60000);
        byte[] b = new byte[1 + 8 + 1 + 4 + n];
        b[0] = 9;
        Proto.put64(b, 1, 0L);          // sequence=0：不要确认回包
        b[9] = (byte) (paste ? 1 : 0);
        Proto.put32(b, 10, n);
        System.arraycopy(s, 0, b, 14, n);
        return b;
    }

    /** RESET_VIDEO：让编码器重启，立刻吐出新的 会话包 + 配置包 + 关键帧。 */
    static byte[] resetVideo() {
        return new byte[]{17};
    }

    private static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 8);
        b[o + 1] = (byte) v;
    }
}
