package com.lancast.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 遥控 / 预览：在手机上看到后台虚拟屏里的画面（本机回环，不占电视带宽），
 * 在预览上点按、滑动就是操作电视上正在播放的那个应用；下面还有方向键、文字输入等。
 */
public class RemoteActivity extends Activity
        implements SurfaceHolder.Callback, VideoPlayer.Listener, RelayClient.Listener {

    private static final int C_BG = 0xFF0B1030;
    private static final int C_ACCENT = 0xFF4C6FFF;

    private RelayClient client;
    private VideoPlayer player;
    private FrameLayout box;
    private SurfaceView sv;
    private TextView title;
    private TextView hint;
    private int vw;
    private int vh;
    private volatile boolean stopped = true;
    private Thread previewThread;
    private volatile Socket previewSock;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        client = RelayClient.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        player = new VideoPlayer(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(14), dp(10), dp(10), dp(6));
        title = new TextView(this);
        title.setTextSize(15);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button stop = padButton("停止投屏");
        stop.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                client.stopCast();
                finish();
            }
        });
        top.addView(stop);
        root.addView(top);

        box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        box.addView(sv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        hint = new TextView(this);
        hint.setText("正在等待画面…（预览最多等 2 秒出图）");
        hint.setTextColor(0xFF9AA4D6);
        hint.setTextSize(13);
        box.addView(hint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(buildPad());
        setContentView(root);

        box.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                fit();
            }
        });

        sv.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                int w = v.getWidth();
                int h = v.getHeight();
                if (w <= 0 || h <= 0) {
                    return true;
                }
                float u = e.getX() / w;
                float vv = e.getY() / h;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        client.touch(0, u, vv);
                        break;
                    case MotionEvent.ACTION_MOVE:
                        client.touch(2, u, vv);
                        break;
                    case MotionEvent.ACTION_UP:
                        client.touch(1, u, vv);
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        client.touch(3, u, vv);
                        break;
                    default:
                        break;
                }
                return true;
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        client.addListener(this);
        updateTitle();
        player.start();
        if (sv.getHolder().getSurface() != null && sv.getHolder().getSurface().isValid()) {
            player.setSurface(sv.getHolder().getSurface());
        }
        startPreview();
        if (!client.isCasting()) {
            finish();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        client.removeListener(this);
        stopPreview();
        player.stop();
    }

    @Override
    public void onChanged() {
        updateTitle();
        if (!client.isCasting()) {
            finish();
        }
    }

    private void updateTitle() {
        title.setText("遥控：" + client.castLabel + "  →  " + client.castTvName);
    }

    // --------------------------------------------------------------- 预览

    private void startPreview() {
        stopPreview();
        stopped = false;
        previewThread = new Thread(new Runnable() {
            @Override
            public void run() {
                previewLoop();
            }
        }, "lancast-preview");
        previewThread.start();
    }

    private void stopPreview() {
        stopped = true;
        Socket s = previewSock;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        Thread t = previewThread;
        previewThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    private void previewLoop() {
        while (!stopped) {
            Socket s = null;
            try {
                int port = client.previewPort();
                String token = client.previewToken();
                if (port <= 0 || token == null || token.length() == 0) {
                    Thread.sleep(500);
                    continue;
                }
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                previewSock = s;
                s.setTcpNoDelay(true);
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
                Proto.writeMsg(s.getOutputStream(), Proto.T_HELLO,
                        (Proto.MAGIC + "\n" + token + "\nremote").getBytes("UTF-8"));
                int[] t = new int[1];
                while (!stopped) {
                    byte[] m = Proto.readMsg(in, t);
                    switch (t[0]) {
                        case Proto.T_SESSION:
                            if (m.length >= 8) {
                                final int w = Proto.i32(m, 0);
                                final int h = Proto.i32(m, 4);
                                player.onSession(w, h);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        vw = w;
                                        vh = h;
                                        fit();
                                    }
                                });
                            }
                            break;
                        case Proto.T_CONFIG:
                            player.onConfig(m);
                            break;
                        case Proto.T_FRAME:
                            if (m.length > 9) {
                                player.onFrame((m[0] & 1) != 0, Proto.i64(m, 1), m, 9, m.length - 9);
                                hideHint();
                            }
                            break;
                        default:
                            break;
                    }
                }
            } catch (Throwable e) {
                // 连接断开就重连（投屏切换应用/重启编码器时会发生）
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!stopped) {
                try {
                    Thread.sleep(800);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private boolean hintHidden;

    private void hideHint() {
        if (hintHidden) {
            return;
        }
        hintHidden = true;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                hint.setVisibility(View.GONE);
            }
        });
    }

    private void fit() {
        int cw = box.getWidth();
        int ch = box.getHeight();
        if (cw <= 0 || ch <= 0 || vw <= 0 || vh <= 0) {
            return;
        }
        float s = Math.min((float) cw / vw, (float) ch / vh);
        int w = Math.round(vw * s);
        int h = Math.round(vh * s);
        ViewGroup.LayoutParams cur = sv.getLayoutParams();
        if (cur != null && cur.width == w && cur.height == h) {
            return;
        }
        sv.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
    }

    // --------------------------------------------------------------- 按键区

    private View buildPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setPadding(dp(10), dp(6), dp(10), dp(12));
        pad.addView(padRow(keyButton("返回", 4), keyButton("▲", 19), actionButton("输入文字", new Runnable() {
            @Override
            public void run() {
                askText();
            }
        })));
        pad.addView(padRow(keyButton("◀", 21), keyButton("确定", 23), keyButton("▶", 22)));
        pad.addView(padRow(actionButton("重启应用", new Runnable() {
            @Override
            public void run() {
                client.restartApp();
            }
        }), keyButton("▼", 20), keyButton("播放/暂停", 85)));
        return pad;
    }

    private LinearLayout padRow(Button... bs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (Button b : bs) {
            row.addView(b);
        }
        return row;
    }

    private Button padButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable();
        g.setColor(C_ACCENT);
        g.setCornerRadius(dp(10));
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private Button keyButton(String text, final int code) {
        Button b = padButton(text);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                client.key(0, code, 0);
                client.key(1, code, 0);
            }
        });
        return b;
    }

    private Button actionButton(String text, final Runnable r) {
        Button b = padButton(text);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                r.run();
            }
        });
        return b;
    }

    private void askText() {
        final EditText et = new EditText(this);
        et.setHint("先在预览里点一下输入框，再在这里输入（支持中文）");
        new AlertDialog.Builder(this).setTitle("输入文字").setView(et)
                .setPositiveButton("发送", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String s = et.getText().toString();
                        if (s.length() > 0) {
                            client.pasteText(s);
                        }
                    }
                }).setNegativeButton("取消", null).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // --------------------------------------------------------------- Surface

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        player.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        player.setSurface(null);
    }

    @Override
    public void onNeedKeyframe() {
        // 预览不主动要关键帧（那会让电视端的解码器也重建）；编码器每 2 秒会自然出一个关键帧
    }

    @Override
    public void onError(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                hint.setText("预览解码出错：" + msg);
                hint.setVisibility(View.VISIBLE);
            }
        });
    }
}
