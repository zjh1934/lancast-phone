package com.lancast.phone;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * H.264 硬解码播放器：接收 SESSION / CONFIG / FRAME，解码后直接渲染到 Surface。
 * 解码跑在自己的线程里，网络线程只负责把包丢进队列。
 */
final class VideoPlayer implements Runnable {
    private static final String TAG = "LanCastPlayer";

    interface Listener {
        /** 解码器需要一个新的关键帧（在解码线程里回调，实现里不要做耗时操作）。 */
        void onNeedKeyframe();

        /** 解码器创建失败或解码出错（带原因，已限流）。 */
        void onError(String msg);
    }

    private static final int P_FRAME = 1;
    private static final int P_SURFACE = 2;

    private static final class Pkt {
        final int type;
        int gen;
        boolean key;
        long pts;
        byte[] buf;
        int off;
        int len;

        Pkt(int type) {
            this.type = type;
        }
    }

    private final Listener listener;
    private final LinkedBlockingQueue<Pkt> queue = new LinkedBlockingQueue<Pkt>();
    private volatile Surface surface;
    private volatile boolean running;
    private Thread thread;

    // 最新的会话参数；gen 每变一次，解码器就要在下一个关键帧处重建
    private volatile int cfgW;
    private volatile int cfgH;
    private volatile byte[] cfgData;
    private volatile int gen;
    private boolean skipUntilKey;
    private long lastKeyReq;
    private long lastErr;

    VideoPlayer(Listener l) {
        listener = l;
    }

    synchronized void start() {
        if (running) {
            return;
        }
        queue.clear();
        skipUntilKey = false;
        running = true;
        thread = new Thread(this, "video-decode");
        thread.start();
    }

    synchronized void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        queue.clear();
    }

    void setSurface(Surface s) {
        surface = s;
        queue.offer(new Pkt(P_SURFACE));
    }

    void onSession(int w, int h) {
        cfgW = w;
        cfgH = h;
        gen++;
    }

    void onConfig(byte[] cfg) {
        cfgData = cfg;
        gen++;
    }

    void onFrame(boolean key, long pts, byte[] buf, int off, int len) {
        // 解码跟不上时，丢到下一个关键帧，避免延迟越积越大
        if (skipUntilKey) {
            if (!key) {
                return;
            }
            skipUntilKey = false;
            queue.clear();
        } else if (queue.size() > 90) {
            if (!key) {
                skipUntilKey = true;
                return;
            }
            queue.clear();
        }
        Pkt p = new Pkt(P_FRAME);
        p.gen = gen;
        p.key = key;
        p.pts = pts;
        p.buf = buf;
        p.off = off;
        p.len = len;
        queue.offer(p);
    }

    @Override
    public void run() {
        MediaCodec codec = null;
        int codecGen = -1;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            Pkt p;
            try {
                p = queue.poll(12, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            try {
                if (p != null) {
                    if (p.type == P_SURFACE) {
                        release(codec);
                        codec = null;
                        codecGen = -1;
                        if (surface != null) {
                            requestKey();
                        }
                    } else {
                        if (codec != null && p.gen != codecGen) {
                            if (p.gen < codecGen) {
                                continue; // 旧会话遗留的帧
                            }
                            release(codec); // 新会话：重建解码器
                            codec = null;
                        }
                        if (codec == null) {
                            if (!p.key) {
                                continue;
                            }
                            codec = create();
                            if (codec == null) {
                                requestKey();
                                continue;
                            }
                            codecGen = p.gen;
                        }
                        feed(codec, p);
                    }
                }
                if (codec != null) {
                    drain(codec);
                }
            } catch (Throwable t) {
                Log.w(TAG, "decode error: " + t);
                error("解码出错：" + t);
                release(codec);
                codec = null;
                codecGen = -1;
                requestKey();
            }
        }
        release(codec);
    }

    private MediaCodec create() {
        Surface s = surface;
        int w = cfgW;
        int h = cfgH;
        byte[] cfg = cfgData;
        if (s == null || !s.isValid() || w <= 0 || h <= 0 || cfg == null) {
            return null;
        }
        byte[][] csd = splitCsd(cfg);
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(csd[0]));
        if (csd[1] != null) {
            f.setByteBuffer("csd-1", ByteBuffer.wrap(csd[1]));
        }
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(512 * 1024, w * h));
        if (Build.VERSION.SDK_INT >= 30) {
            f.setInteger("low-latency", 1);
        }
        MediaCodec c = null;
        try {
            c = MediaCodec.createDecoderByType("video/avc");
            c.configure(f, s, null, 0);
            c.start();
            return c;
        } catch (Throwable t) {
            Log.w(TAG, "create decoder failed: " + t);
            error("创建解码器失败：" + t);
            if (c != null) {
                try {
                    c.release();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private void feed(MediaCodec codec, Pkt p) {
        int idx = codec.dequeueInputBuffer(20000);
        if (idx < 0) {
            requestKey(); // 解码器输入满了：丢这一帧并请求新的关键帧
            return;
        }
        ByteBuffer in = codec.getInputBuffer(idx);
        if (in == null || in.capacity() < p.len) {
            throw new IllegalStateException("frame too large: " + p.len);
        }
        in.clear();
        in.put(p.buf, p.off, p.len);
        codec.queueInputBuffer(idx, 0, p.len, p.pts, 0);
    }

    private void drain(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int guard = 0; guard < 8; guard++) {
            int oi = codec.dequeueOutputBuffer(info, 0);
            if (oi >= 0) {
                codec.releaseOutputBuffer(oi, true);
            } else if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            }
        }
    }

    private static void release(MediaCodec c) {
        if (c == null) {
            return;
        }
        try {
            c.stop();
        } catch (Throwable ignored) {
        }
        try {
            c.release();
        } catch (Throwable ignored) {
        }
    }

    private void error(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastErr < 5000) {
            return;
        }
        lastErr = now;
        Listener l = listener;
        if (l != null) {
            l.onError(msg);
        }
    }

    private void requestKey() {
        long now = System.currentTimeMillis();
        if (now - lastKeyReq < 1500) {
            return;
        }
        lastKeyReq = now;
        Listener l = listener;
        if (l != null) {
            l.onNeedKeyframe();
        }
    }

    /** 把 Annex-B 配置包拆成 SPS / PPS（各自带 00 00 00 01 起始码）。 */
    static byte[][] splitCsd(byte[] cfg) {
        byte[] sps = null;
        byte[] pps = null;
        int n = cfg.length;
        int[] starts = new int[16];
        int[] scLen = new int[16];
        int cnt = 0;
        int i = 0;
        while (i + 3 <= n && cnt < 16) {
            if (cfg[i] == 0 && cfg[i + 1] == 0) {
                if (cfg[i + 2] == 1) {
                    starts[cnt] = i;
                    scLen[cnt] = 3;
                    cnt++;
                    i += 3;
                    continue;
                }
                if (i + 4 <= n && cfg[i + 2] == 0 && cfg[i + 3] == 1) {
                    starts[cnt] = i;
                    scLen[cnt] = 4;
                    cnt++;
                    i += 4;
                    continue;
                }
            }
            i++;
        }
        for (int k = 0; k < cnt; k++) {
            int begin = starts[k] + scLen[k];
            int end = (k + 1 < cnt) ? starts[k + 1] : n;
            if (begin >= end) {
                continue;
            }
            int type = cfg[begin] & 0x1f;
            byte[] nal = new byte[4 + (end - begin)];
            nal[3] = 1;
            System.arraycopy(cfg, begin, nal, 4, end - begin);
            if (type == 7 && sps == null) {
                sps = nal;
            } else if (type == 8 && pps == null) {
                pps = nal;
            }
        }
        if (sps == null) {
            return new byte[][]{cfg, null};
        }
        return new byte[][]{sps, pps};
    }
}
