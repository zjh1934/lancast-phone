package com.lancast.tv;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** 硬解码：H.264 -> SurfaceView，可选 AAC -> AudioTrack。零第三方依赖，老电视也跑得动。 */
public class Decoder {
    private static final String TAG = "LanCast/Decoder";
    private Surface surface;
    private MediaCodec video;
    private MediaCodec audio;
    private AudioTrack track;
    private byte[] audioCsd;
    private volatile boolean running;
    private Thread vDrain, aDrain;
    private volatile long lastVideoNs;
    private final Runnable onFatal;

    public Decoder() { this(null); }
    public Decoder(Runnable onFatal) { this.onFatal = onFatal; }

    private void fatal() { if (onFatal != null) try { onFatal.run(); } catch (Exception ignored) {} }

    public synchronized void start(Surface s, int w, int h, boolean withAudio) {
        stop();
        if (s == null || !s.isValid()) { Log.w(TAG, "Surface 未就绪"); return; }
        surface = s;
        running = true;
        audioCsd = null;
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            video = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            video.configure(f, surface, null, 0);
            video.start();
        } catch (Exception e) {
            Log.e(TAG, "视频解码器启动失败", e);
            RuntimeLog.e("DECODER", "视频解码器启动失败 " + w + "x" + h + ": "
                    + Log.getStackTraceString(e));
            video = null; running = false; fatal(); return;
        }
        vDrain = new Thread(this::drainVideo, "lancast-vdec");
        vDrain.setDaemon(true); vDrain.start();
        if (withAudio) startAudio();
    }

    private synchronized void startAudio() {
        if (audio != null || audioCsd == null) return;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2);
            f.setByteBuffer("csd-0", ByteBuffer.wrap(audioCsd));
            audio = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audio.configure(f, null, null, 0);
            audio.start();
            int min = AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(44100)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(Math.max(min * 2, 16384))
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
            track.play();
            aDrain = new Thread(this::drainAudio, "lancast-adec");
            aDrain.setDaemon(true); aDrain.start();
        } catch (Exception e) {
            Log.e(TAG, "音频解码器启动失败", e);
            RuntimeLog.e("DECODER", "音频解码器启动失败: " + Log.getStackTraceString(e));
            audio = null; fatal();
        }
    }

    public void feed(Protocol.Frame f) {
        if (!running || f == null) return;
        synchronized (this) {
            switch (f.type) {
                case Protocol.T_CONFIG:
                    queue(video, f.data, f.data.length, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                    break;
                case Protocol.T_FRAME:
                case Protocol.T_KEYFRAME:
                    if (video != null) { queue(video, f.data, f.data.length, 0); lastVideoNs = System.nanoTime(); }
                    break;
                case Protocol.T_AUDIO_CONFIG:
                    audioCsd = Arrays.copyOf(f.data, f.data.length);
                    startAudio();
                    break;
                case Protocol.T_AUDIO_FRAME:
                    if (audio != null) queue(audio, f.data, f.data.length, 0);
                    break;
                case Protocol.T_HEARTBEAT:
                    lastVideoNs = System.nanoTime();
                    break;
                default: break;
            }
        }
    }

    /** scrcpy 的 MediaCodec 输出/输入缓冲处理：拿不到输入缓冲时有限重试，不静默丢帧。 */
    private static void queue(MediaCodec c, byte[] d, int len, int flags) {
        if (c == null || d == null) return;
        try {
            int idx = -1;
            for (int i = 0; i < 12 && idx < 0; i++) {
                idx = c.dequeueInputBuffer(200);
                if (idx < 0) Thread.sleep(20);
            }
            if (idx < 0) {
                Log.w(TAG, "输入缓冲持续不可用，丢弃 1 帧 type=" + flags);
                RuntimeLog.w("DECODER", "输入缓冲持续不可用，丢弃 1 帧 type=" + flags);
                return;
            }
            ByteBuffer b = c.getInputBuffer(idx);
            if (b == null) return;
            b.clear();
            int n = Math.min(len, b.capacity());
            b.put(d, 0, n);
            c.queueInputBuffer(idx, 0, n, 0, flags);
        } catch (IllegalStateException e) {
            Log.w(TAG, "queue 输入缓冲失败 " + e);
            RuntimeLog.w("DECODER", "queue 输入缓冲失败: " + e);
        } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private void drainVideo() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = video;
            if (c == null) break;
            try {
                int idx = c.dequeueOutputBuffer(bi, 10000);
                if (idx >= 0) c.releaseOutputBuffer(idx, bi.size > 0);
                else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { /* 无需处理 */ }
            } catch (IllegalStateException e) { break; }
              catch (Exception ignored) {}
        }
    }

    private void drainAudio() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = audio;
            if (c == null) break;
            try {
                int idx = c.dequeueOutputBuffer(bi, 10000);
                if (idx >= 0) {
                    ByteBuffer b = c.getOutputBuffer(idx);
                    if (b != null && bi.size > 0 && track != null) {
                        b.position(bi.offset); b.limit(bi.offset + bi.size);
                        byte[] pcm = new byte[bi.size];
                        b.get(pcm);
                        track.write(pcm, 0, pcm.length);
                    }
                    c.releaseOutputBuffer(idx, false);
                }
            } catch (IllegalStateException e) { break; }
              catch (Exception ignored) {}
        }
    }

    public synchronized void stop() {
        running = false;
        try { if (video != null) { video.stop(); video.release(); } } catch (Exception ignored) {}
        try { if (audio != null) { audio.stop(); audio.release(); } } catch (Exception ignored) {}
        try { if (track != null) { track.stop(); track.release(); } } catch (Exception ignored) {}
        video = null; audio = null; track = null; audioCsd = null;
        vDrain = null; aDrain = null;
    }

    public boolean isRunning() { return running; }
    public long idleMs() { return (System.nanoTime() - lastVideoNs) / 1000000L; }
}
