package com.lancast.phone;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/** 硬件编码：虚拟屏 Surface -> H.264 -> 局域网；可选 应用内声音 -> AAC。 */
public class Encoder {
    private static final String TAG = "LanCast/Enc";
    public interface Sink { void frame(byte type, byte[] buf, int off, int len); }

    private volatile boolean running;
    private MediaCodec venc, aenc;
    private AudioRecord rec;
    private byte[] videoConfig;
    private Sink sink;
    private Thread vout, sync, ain, aout;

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

    public void startAudio(MediaProjection mp, Sink s) {
        if (mp == null) return;
        try {
            AudioPlaybackCaptureConfiguration cap = new AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build();
            int rate = 44100;
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(min * 2, 16384);
            AudioFormat af = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            rec = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(cap)
                    .setAudioFormat(af)
                    .setBufferSizeInBytes(bufSize).build();

            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            aenc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aenc.start();
            rec.startRecording();

            ain = new Thread(() -> {
                while (running) {
                    MediaCodec c = aenc;
                    if (c == null || rec == null) break;
                    try {
                        int idx = c.dequeueInputBuffer(10000);
                        if (idx < 0) continue;
                        ByteBuffer b = c.getInputBuffer(idx);
                        b.clear();
                        int n = rec.read(b, b.capacity());
                        if (n > 0) c.queueInputBuffer(idx, 0, n, System.nanoTime() / 1000, 0);
                        else c.queueInputBuffer(idx, 0, 0, 0, 0);
                    } catch (Exception e) { break; }
                }
            }, "lancast-ain");
            ain.setDaemon(true); ain.start();

            aout = new Thread(() -> {
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                while (running) {
                    MediaCodec c = aenc;
                    if (c == null) break;
                    try {
                        int idx = c.dequeueOutputBuffer(bi, 10000);
                        if (idx >= 0) {
                            ByteBuffer b = c.getOutputBuffer(idx);
                            if (b != null && bi.size > 0) {
                                b.position(bi.offset); b.limit(bi.offset + bi.size);
                                byte[] d = new byte[bi.size];
                                b.get(d);
                                if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0)
                                    s.frame(Protocol.T_AUDIO_CONFIG, d, 0, d.length);
                                else s.frame(Protocol.T_AUDIO_FRAME, d, 0, d.length);
                            }
                            c.releaseOutputBuffer(idx, false);
                        }
                    } catch (IllegalStateException e) { break; }
                      catch (Throwable ignored) {}
                }
            }, "lancast-aout");
            aout.setDaemon(true); aout.start();
        } catch (Throwable t) {
            Log.w(TAG, "音频投送不可用（不影响画面）", t);
            try { if (rec != null) rec.release(); } catch (Exception ignored) {}
            rec = null; aenc = null;
        }
    }

    public void stop() {
        running = false;
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception ignored) {}
        try { if (venc != null) { venc.stop(); venc.release(); } } catch (Exception ignored) {}
        try { if (aenc != null) { aenc.stop(); aenc.release(); } } catch (Exception ignored) {}
        rec = null; venc = null; aenc = null;
        if (vout != null) vout.interrupt();
        if (sync != null) sync.interrupt();
        if (ain != null) ain.interrupt();
        if (aout != null) aout.interrupt();
    }
}
