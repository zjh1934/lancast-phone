package com.lancast.phone;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/** 硬件编码：后台虚拟屏 Surface -> H.264 -> 局域网。2.0 已移除 MediaProjection 音频捕获。 */
public class Encoder {
    private static final String TAG = "LanCast/Enc";
    public interface Sink { void frame(byte type, byte[] buf, int off, int len); }

    private volatile boolean running;
    private MediaCodec venc;
    private byte[] videoConfig;
    private Sink sink;
    private Thread vout, sync;

    public Surface startVideo(int w, int h, int fps, int bitrate, Sink s) throws Exception {
        this.sink = s;
        running = true;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        venc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface surface = venc.createInputSurface();
        venc.start();
        vout = new Thread(this::videoOut, "lancast-venc");
        vout.setDaemon(true); vout.start();
        sync = new Thread(() -> {
            while (running) {
                try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                requestSync();
            }
        }, "lancast-sync");
        sync.setDaemon(true); sync.start();
        return surface;
    }

    public void requestSync() {
        MediaCodec c = venc;
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Throwable ignored) {}
    }

    private void emit(byte type, byte[] d) {
        Sink s = sink;
        if (s != null && d != null) s.frame(type, d, 0, d.length);
    }

    private void videoOut() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = venc;
            if (c == null) break;
            try {
                int idx = c.dequeueOutputBuffer(bi, 10000);
                if (idx >= 0) {
                    ByteBuffer b = c.getOutputBuffer(idx);
                    if (b != null && bi.size > 0) {
                        b.position(bi.offset);
                        b.limit(bi.offset + bi.size);
                        byte[] d = new byte[bi.size];
                        b.get(d);
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            videoConfig = d;
                            emit(Protocol.T_CONFIG, d);
                        } else {
                            boolean key = (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            if (key && videoConfig != null) emit(Protocol.T_CONFIG, videoConfig);
                            emit(key ? Protocol.T_KEYFRAME : Protocol.T_FRAME, d);
                        }
                    }
                    c.releaseOutputBuffer(idx, false);
                }
            } catch (IllegalStateException e) { break; }
              catch (Throwable ignored) {}
        }
    }

    public void stop() {
        running = false;
        try { if (venc != null) { venc.stop(); venc.release(); } } catch (Exception ignored) {}
        venc = null;
        if (vout != null) vout.interrupt();
        if (sync != null) sync.interrupt();
    }
}
