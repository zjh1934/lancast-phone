package com.lancast.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements SurfaceHolder.Callback, CastService.Listener {
    private static final String DEFAULT_HINT = "【菜单】诊断 · 连按两次【信息】回传日志 · 【返回】退出确认";

    private SurfaceView surfaceView;
    private TextView tvState, tvLabel, tvIp, tvCode, tvHint;
    private ListView recentList;
    private ArrayAdapter<String> adapter;
    private List<String[]> recents = new ArrayList<>();
    private boolean diagnosticMode;
    private View infoCard, colLeft, colRight;
    private String lastIp, lastCode;
    private long lastInfoMs;
    private final Runnable hideCard = () -> infoCard.setVisibility(View.GONE);
    private final Runnable resetHint = () -> {
        tvHint.setText(DEFAULT_HINT);
        infoCard.post(this::fitUi);
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        RuntimeLog.init(this);
        RuntimeLog.i("UI", "MainActivity onCreate");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        surfaceView = findViewById(R.id.surface);
        surfaceView.getHolder().addCallback(this);
        tvState = findViewById(R.id.tv_state);
        tvLabel = findViewById(R.id.tv_label);
        tvIp = findViewById(R.id.tv_ip);
        tvCode = findViewById(R.id.tv_code);
        tvHint = findViewById(R.id.tv_hint);
        recentList = findViewById(R.id.recent);
        infoCard = findViewById(R.id.info_card);
        colLeft = findViewById(R.id.col_left);
        colRight = findViewById(R.id.col_right);
        // TV 上"无任何 View 获得焦点"会导致首次方向键无响应；SurfaceView 已声明不抢焦点
        infoCard.requestFocus();

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1,
                new ArrayList<String>()) {
            @Override public View getView(int pos, View cv, ViewGroup parent) {
                View v = super.getView(pos, cv, parent);
                if (v instanceof TextView) {
                    TextView t = (TextView) v;
                    t.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                            TvUi.toPx(13, TvUi.scaleOf(MainActivity.this)));
                    t.setTextColor(Color.parseColor("#E2E8F0"));
                    t.setSingleLine(true);
                    t.setEllipsize(TextUtils.TruncateAt.END);
                }
                return v;
            }
        };
        recentList.setAdapter(adapter);
        recentList.setOnItemClickListener((p, v, pos, id) -> {
            if (diagnosticMode) {
                // 诊断面板最后一项 = 一键回传日志
                String item = adapter.getItem(pos);
                if (item == null) return;
                if (item.contains("一键回传")) oneKeyLogs();
                else if (item.contains("退出应用")) {
                    RuntimeLog.event("UI", "诊断面板选中 退出应用");
                    finish();
                }
                return;
            }
            if (pos < recents.size()) {
                String[] item = recents.get(pos);
                CastService s = CastService.get();
                if (s != null) s.requestSwitch(item[0], item[1]);
                hideRecent();
                setHint("已请求手机切换到 · " + item[1]);
            }
        });
        Intent i = new Intent(this, CastService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        refreshNetwork();
        infoCard.post(this::fitUi);
    }

    /** 运行时按 960×540 逻辑基准适配，避免 density 不自洽时大字折行/裁切。 */
    private void fitUi() {
        TvUi.fit(this, infoCard, colLeft, colRight, recentList);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            infoCard.requestFocus();
            infoCard.post(this::fitUi);
        }
    }

    private void refreshNetwork() {
        String ip = Config.localIp(this), code = Config.pairCode(this);
        boolean changed = !ip.equals(lastIp) || !code.equals(lastCode);
        if (changed) {
            lastIp = ip; lastCode = code;
            tvIp.setText(ip);
            tvCode.setText(code);
            infoCard.post(this::fitUi);
        }
        tvIp.postDelayed(this::refreshNetwork, 5000);
    }

    private void refreshRecent() {
        recents = Config.recent(this);
        ArrayList<String> names = new ArrayList<>();
        for (String[] s : recents) names.add("切换到 · " + s[1]);
        adapter.clear();
        adapter.addAll(names);
        adapter.notifyDataSetChanged();
    }

    private void hideRecent() {
        recentList.setVisibility(View.GONE);
        // 面板是半透明的，收起后恢复右半屏 IP/配对码
        colRight.setVisibility(View.VISIBLE);
        infoCard.requestFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        CastService.setListener(this);
        if (recentList.getVisibility() != View.VISIBLE) refreshRecent();
    }

    @Override protected void onPause() { super.onPause(); CastService.setListener(null); }

    @Override public void onState(String state, String label) {
        tvState.setText(state);
        tvLabel.setText(label == null || label.isEmpty() ? "等待手机投屏" : "正在投屏：" + label);
        if (recentList.getVisibility() != View.VISIBLE) refreshRecent();
        infoCard.removeCallbacks(hideCard);
        if ("正在投屏".equals(state)) {
            // 画面起来后信息卡自动淡出，别挡住电视上正在播的内容
            infoCard.setVisibility(View.VISIBLE);
            infoCard.postDelayed(hideCard, 3500);
        } else {
            // 待机时 IP / 配对码一直显示，方便手机端手动填
            infoCard.setVisibility(View.VISIBLE);
        }
    }

    private void showInfoCard() {
        infoCard.setVisibility(View.VISIBLE);
        infoCard.post(this::fitUi);
        infoCard.removeCallbacks(hideCard);
        if ("正在投屏".equals(tvState.getText().toString()))
            infoCard.postDelayed(hideCard, 3500);
    }

    private void setHint(String s) {
        tvHint.setText(s);
        tvHint.removeCallbacks(resetHint);
        tvHint.postDelayed(resetHint, 5000);
        infoCard.post(this::fitUi);
    }

    @Override public void surfaceCreated(SurfaceHolder h) {
        CastService s = CastService.get();
        if (s != null) s.setSurface(h.getSurface());
    }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) {
        CastService s = CastService.get();
        if (s != null) s.setSurface(null);
    }

    // ---- 遥控器按键：统一走 dispatchKeyEvent ----
    // onKeyDown 是事件处理链最后一环，PhoneWindow 可能先消费 MENU，焦点 View 也可能
    // 先吃掉方向键；dispatchKeyEvent 是窗口分发入口，官方 Media3 TV 文档与 TV 按键
    // 分发实践都推荐在这里统一拦截。见 THIRD_PARTY.md。
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        // 面板打开时方向/确认交给 ListView 自己滚动和选中，别在 Activity 层吞掉
        if (recentList != null && recentList.getVisibility() == View.VISIBLE && isNavKey(code))
            return super.dispatchKeyEvent(e);
        if (!isHandledKey(code)) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            RuntimeLog.d("KEY", "遥控器 down code=" + code + " 面板=" + recentList.getVisibility());
            handleKey(code);
        }
        return true;
    }

    private static boolean isNavKey(int c) {
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                return true;
            default: return false;
        }
    }

    private static boolean isHandledKey(int c) {
        if (isNavKey(c)) return true;
        switch (c) {
            case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_INFO:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_VOLUME_UP: case KeyEvent.KEYCODE_VOLUME_DOWN:
                return true;
            default: return false;
        }
    }

    private void handleKey(int code) {
        showInfoCard();
        final CastService s = CastService.get();
        final boolean phone = s != null && s.hasPhone();

        if (recentList.getVisibility() == View.VISIBLE) {
            // 面板打开时，方向/确认已在 dispatchKeyEvent 交给 ListView
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU
                    || code == KeyEvent.KEYCODE_INFO) {
                hideRecent();
                setHint("面板已收起 · 菜单键可再次打开");
            }
            return;
        }

        if (code == KeyEvent.KEYCODE_INFO) {
            long now = System.currentTimeMillis();
            if (now - lastInfoMs < 2500) {
                lastInfoMs = 0;
                oneKeyLogs(); // 连按两次【信息】= 一键回传，不占用已有按键语义
            } else {
                lastInfoMs = now;
                showDiagnostics();
            }
            return;
        }
        if (code == KeyEvent.KEYCODE_MENU) { togglePanel(); return; }

        if (code == KeyEvent.KEYCODE_BACK) {
            // 对齐 Android TV「电视导览 / 返回按钮操作」与 TV 应用核对清单：
            // BACK 行为必须一致可预测；退出用带 NO/YES 的确认对话框（D-pad 可达），
            // 不用"连按两次"劫持系统返回语义——那是 1.8 的错解，用户仍退不出去。
            RuntimeLog.event("UI", "BACK：弹出退出确认对话框");
            new AlertDialog.Builder(this)
                    .setTitle("退出后台投屏？")
                    .setMessage("电视端将停止接收画面。手机端投屏也会一并停止。")
                    .setNegativeButton("否", (d, w) -> setHint("已取消 · 继续等待投屏"))
                    .setPositiveButton("是，退出", (d, w) -> {
                        boolean stopped = s != null && s.requestStop();
                        RuntimeLog.event("UI", "确认退出 stopped=" + stopped);
                        finish();
                    })
                    .show();
            return;
        }

        // 没连手机时，确认键打开诊断面板，按键立刻有可见作用
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) && !phone) {
            showDiagnostics();
            return;
        }

        boolean sent = s != null && s.requestKey(code);
        if (phone) setHint(sent ? "已转发到手机：" + keyName(code) : "转发失败 · 检查控制通道");
        else setHint("遥控器正常 · " + keyName(code) + " 已收到，等待手机连接");
    }

    private void togglePanel() {
        refreshRecent();
        if (recents.isEmpty()) showDiagnostics(); else showRecent();
    }

    private void showRecent() {
        diagnosticMode = false;
        refreshRecent();
        colRight.setVisibility(View.INVISIBLE);
        recentList.setVisibility(View.VISIBLE);
        recentList.requestFocus();
        recentList.setSelection(0);
        setHint("最近投屏 · 方向键选择，确认切换，返回收起");
    }

    /** 纯本地诊断面板：IP 拿不到时也能用遥控器查到原因，不依赖手机连接。 */
    private void showDiagnostics() {
        diagnosticMode = true;
        ArrayList<String> lines = new ArrayList<>(Config.networkInfo(this));
        CastService s = CastService.get();
        lines.add("手机连接：" + (s != null && s.hasPhone() ? "已连接" : "未连接"));
        lines.add("前台服务：" + (s != null ? "运行中" : "未运行"));
        lines.add("日志：" + RuntimeLog.lineCount() + " 行 / 本机已落盘");
        lines.add("▶ 一键回传日志到手机（选中按确认；或连按两次【信息】键）");
        lines.add("▶ 退出应用（选中按确认；或按【返回】在确认框选「是，退出」）");
        lines.add("【返回】或【菜单】收起面板");
        adapter.clear();
        adapter.addAll(lines);
        adapter.notifyDataSetChanged();
        // 半透明面板下方若还显示右半屏文字会叠字，诊断里已含 IP 与配对码
        colRight.setVisibility(View.INVISIBLE);
        recentList.setVisibility(View.VISIBLE);
        recentList.requestFocus();
        recentList.setSelection(0);
        setHint("网络诊断 · 方向键浏览；可回传日志 / 退出应用 / 返回收起");
    }

    /** 电视端一键：把详细日志推给手机，屏幕上有明确反馈。 */
    private void oneKeyLogs() {
        CastService sv = CastService.get();
        boolean ok = sv != null && sv.pushLogsToPhone();
        setHint(ok ? "日志已回传到手机 · 在手机端【设置→日志与诊断】导出"
                : "回传失败：手机未连接 · 日志已保存在电视本机");
        RuntimeLog.event("UI", "一键回传触发，结果=" + ok);
    }

    private static String keyName(int c) {
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: return "方向键 ↑";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "方向键 ↓";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "方向键 ←";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "方向键 →";
            case KeyEvent.KEYCODE_DPAD_CENTER: return "确认";
            case KeyEvent.KEYCODE_ENTER: return "确认";
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: return "播放/暂停";
            case KeyEvent.KEYCODE_MEDIA_NEXT: return "下一个";
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return "上一个";
            case KeyEvent.KEYCODE_VOLUME_UP: return "音量 +";
            case KeyEvent.KEYCODE_VOLUME_DOWN: return "音量 -";
            default: return "按键 " + c;
        }
    }
}
