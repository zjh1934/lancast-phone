package com.lancast.phone;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.graphics.PorterDuff;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ProgressBar;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.RadioButton;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_PERM = 1002;
    private static final int REQ_SHIZUKU = 1003;

    private TextView tvNet, tvShizuku, tvStatus, tvChip, tvTvName, tvAppName, tvChain, tvMode, tvLogInfo, tvLink;
    private Button btnLinkFix;
    private Button btnMode;
    private RadioButton rbShare;
    private EditText etIp, etCode, etSearch;
    private ListView lvTv, lvApps;
    private Spinner spRes, spFps, spBit;
    private RadioButton rbApp, rbScreen;
    private CheckBox cbAudio;
    private Button btnStart, btnStop, btnShizuku, btnManual;
    private View cardKeys, pageCast, pageRemote, pageSettings;
    private View navCast, navRemote, navSettings;

    private ArrayAdapter<String> tvAdapter;
    private AppAdapter appAdapter;
    private final Map<String, String[]> tvs = new LinkedHashMap<>(); // ip -> {name, code}
    private String chosenIp, chosenCode, chosenName;
    private AppEntry chosenApp;
    private Intent pendingStart;
    private long lastTouchAt, lastTouchHintAt;
    private Discovery discovery;
    private MediaProjectionManager mpm;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String state = i.getStringExtra("state");
            String detail = i.getStringExtra("detail");
            if (state == null) state = "待机";
            // 视觉层级：hero 只放大状态词；胶囊承载完整但省略过长的细节
            tvStatus.setText(state);
            if (detail != null && !detail.isEmpty() && !"已停止".equals(state))
                tvChain.setText("链路：" + detail);
            tvChip.setText("状态：" + state
                    + (detail == null || detail.isEmpty() ? "" : " · " + detail));
            if (detail != null && detail.contains(" → "))
                tvAppName.setText("正在投屏：" + detail.split(" → ")[0]);
            else if ("已停止".equals(state) || "待机".equals(state))
                tvAppName.setText(chosenApp == null ? "未选择应用" : "已选 " + chosenApp.label);
            boolean casting = CastService.isCasting();
            btnStart.setEnabled(!casting);
            btnStop.setEnabled(casting);
            btnStart.setAlpha(!casting ? 1f : 0.5f);
            btnStop.setAlpha(casting ? 1f : 0.5f);
            cardKeys.setAlpha(casting ? 1f : 0.6f);
            setRemoteEnabled(casting);
            refreshHero();
            refreshLogInfo();
            refreshLink();
        }
    };

    private void refreshHero() {
        if (chosenName != null && !chosenName.isEmpty()) tvTvName.setText("电视：" + chosenName);
        else if (chosenIp != null && !chosenIp.isEmpty()) tvTvName.setText("电视：" + chosenIp);
        else tvTvName.setText("未连接电视");
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        RuntimeLog.init(this);
        RuntimeLog.i("UI", "MainActivity onCreate");
        // Android 15(targetSdk35) 起强制无边框；Android 16 连 opt-out 都移除。
        // Views 体系用 WindowCompat.setDecorFitsSystemWindows(..., false) 统一各版本表现
        // （enableEdgeToEdge() 属于 androidx.activity，不引额外依赖），再由 setupInsets() 精确避让。
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(0x00000000);
        getWindow().setNavigationBarColor(0x00000000);
        setContentView(R.layout.activity_main);
        mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        bindViews();
        setupInsets();
        setupSpinners();
        setupLists();
        restore();
        Privilege.init(this);
        discovery = new Discovery(this, this::onTvFound);
        discovery.start();
        askPermissions();
        refreshPrivilege();
        refreshLogInfo();
        refreshLink();
        tvShizuku.postDelayed(new Runnable() {
            @Override public void run() {
                Privilege.ensure();
                refreshPrivilege();
                tvShizuku.postDelayed(this, 2500);
            }
        }, 2500);
        tvNet.postDelayed(() -> {
            if (tvs.isEmpty() && etIp.getText().toString().trim().isEmpty()) {
                tvNet.setText("没搜到电视？确认电视端已装并打开、连同一 WiFi；可直接填电视屏幕上显示的 IP 与配对码，点【确定】");
            }
        }, 6000);
    }

    private void bindViews() {
        tvNet = findViewById(R.id.tv_net);
        tvShizuku = findViewById(R.id.tv_shizuku);
        tvStatus = findViewById(R.id.tv_status);
        tvChip = findViewById(R.id.tv_chip);
        tvTvName = findViewById(R.id.tv_tv_name);
        tvAppName = findViewById(R.id.tv_app_name);
        tvChain = findViewById(R.id.tv_chain);
        tvMode = findViewById(R.id.tv_mode);
        btnMode = findViewById(R.id.btn_mode);
        tvChip.setSingleLine(true);
        tvChip.setEllipsize(TextUtils.TruncateAt.END);
        tvChip.setMaxWidth(dp(190));
        etIp = findViewById(R.id.et_ip);
        etCode = findViewById(R.id.et_code);
        etSearch = findViewById(R.id.et_search);
        lvTv = findViewById(R.id.lv_tv);
        lvApps = findViewById(R.id.lv_apps);
        spRes = findViewById(R.id.sp_res);
        spFps = findViewById(R.id.sp_fps);
        spBit = findViewById(R.id.sp_bit);
        rbShare = findViewById(R.id.rb_share);
        rbApp = findViewById(R.id.rb_app);
        rbScreen = findViewById(R.id.rb_screen);
        cbAudio = findViewById(R.id.cb_audio);
        btnStart = findViewById(R.id.btn_start);
        btnStop = findViewById(R.id.btn_stop);
        btnShizuku = findViewById(R.id.btn_shizuku);
        btnManual = findViewById(R.id.btn_manual);
        cardKeys = findViewById(R.id.card_keys);
        tvLogInfo = findViewById(R.id.tv_log_info);
        RadioButton rbAppV = findViewById(R.id.rb_app);
        if (rbAppV != null) rbAppV.setVisibility(Capability.backgroundDisplayLikely()
                ? View.VISIBLE : View.GONE);
        RuntimeLog.event("CAP", "后台虚拟屏可用性=" + Capability.backgroundDisplayLikely()
                + " | " + Capability.reason());
        tvLink = findViewById(R.id.tv_link);
        btnLinkFix = findViewById(R.id.btn_link_fix);
        btnLinkFix.setOnClickListener(v -> onLinkFix());

        btnStart.setOnClickListener(v -> { RuntimeLog.event("UI", "点击 开始投屏"); startCast(); });
        btnMode.setOnClickListener(v -> cycleMode());
        btnStop.setOnClickListener(v -> {
            RuntimeLog.event("UI", "点击 停止投屏");
            startService(new Intent(this, CastService.class)
                    .setAction(CastService.ACTION_STOP));
        });
        btnShizuku.setOnClickListener(v -> shizukuGuide());
        findViewById(R.id.btn_fetch_logs).setOnClickListener(v -> {
            RuntimeLog.event("UI", "用户点击 拉取电视日志");
            startService(new Intent(this, CastService.class)
                    .setAction(CastService.ACTION_GET_LOGS));
            toast("已请求，看首页【连接状态】与下方日志信息");
            refreshLink();
        });
        findViewById(R.id.btn_export_logs).setOnClickListener(v -> {
            RuntimeLog.event("UI", "用户点击 导出全部日志");
            if (!LogExport.share(this)) toast("导出失败，详情见本机日志");
        });
        findViewById(R.id.btn_saveas_logs).setOnClickListener(v -> LogExport.saveAs(this));
        findViewById(R.id.btn_clear_logs).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("清空本机日志")
                        .setMessage("手机与电视日志、导出副本都会删除；不影响软件运行。")
                        .setPositiveButton("清空", (d, w) -> {
                            RuntimeLog.clear(this);
                            refreshLogInfo();
                            toast("日志已清空");
                        })
                        .setNegativeButton("取消", null).show());
        btnManual.setOnClickListener(v -> {
            chosenIp = etIp.getText().toString().trim();
            chosenCode = etCode.getText().toString().trim();
            chosenName = "手动电视";
            if (chosenIp.isEmpty()) { toast("请填电视 IP"); return; }
            Config.saveTv(this, chosenName, chosenIp, chosenCode);
            refreshHero();
            toast("已设定：" + chosenIp);
        });
        View touchPad = findViewById(R.id.touch_pad);
        touchPad.setOnTouchListener((v, ev) -> {
            if (!CastService.isCasting()) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN
                        && System.currentTimeMillis() - lastTouchHintAt > 1500) {
                    lastTouchHintAt = System.currentTimeMillis();
                    toast("请先开始投屏 · 遥控页投屏后才可用");
                }
                return true;
            }
            int a = ev.getActionMasked();
            int act = a == MotionEvent.ACTION_DOWN ? 0
                    : a == MotionEvent.ACTION_MOVE ? 2
                    : (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) ? 1 : -1;
            if (act < 0 || v.getWidth() <= 0 || v.getHeight() <= 0) return true;
            // MOVE 限流：避免一个手势灌出上百条 Binder 调用
            if (act == 2 && System.currentTimeMillis() - lastTouchAt < 30) return true;
            lastTouchAt = System.currentTimeMillis();
            float fx = Math.max(0f, Math.min(1f, ev.getX() / v.getWidth()));
            float fy = Math.max(0f, Math.min(1f, ev.getY() / v.getHeight()));
            startService(new Intent(this, CastService.class)
                    .setAction(CastService.ACTION_TOUCH)
                    .putExtra("action", act).putExtra("fx", fx).putExtra("fy", fy));
            return true;
        });
        ViewGroup keyGrid = findViewById(R.id.grid_keys);
        for (int i = 0; i < keyGrid.getChildCount(); i++) {
            View v = keyGrid.getChildAt(i);
            v.setOnClickListener(k -> {
                Object tag = k.getTag();
                if (tag == null) return;
                startService(new Intent(this, CastService.class)
                        .setAction(CastService.ACTION_KEY)
                        .putExtra("key", Integer.parseInt(tag.toString())));
            });
        }
        etSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { appAdapter.filter(s.toString()); }
            public void afterTextChanged(Editable s) {}
        });
        setupNavigation();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 2026 规范要点：
     * · 不给根容器加 padding（背景要画进系统栏区，否则出现一条白/纯色系统栏带）
     * · header 避让 statusBars + displayCutout（挖孔/灵动岛类区域）
     * · 内容区左右避让 cutout 与 systemGestures 返回手势区
     * · nav_bar 的 paddingBottom 吸收 navigationBars / 手势条 / IME，控件不落进手势区
     * · 滚动内容补底部内边距，避免可点击元素与 home 手势冲突
     */
    private void setupInsets() {
        final View root = findViewById(R.id.root);
        final View header = findViewById(R.id.header);
        final ViewGroup pages = findViewById(R.id.page_container);
        final View nav = findViewById(R.id.nav_bar);
        final int p6 = dp(6), p12 = dp(12), p16 = dp(16), p10 = dp(10);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, ins) -> {
            Insets bars = ins.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets cut  = ins.getInsets(WindowInsetsCompat.Type.displayCutout());
            Insets gest = ins.getInsets(WindowInsetsCompat.Type.systemGestures());
            Insets ime  = ins.getInsets(WindowInsetsCompat.Type.ime());
            int top = Math.max(bars.top, cut.top);
            int left = Math.max(Math.max(bars.left, cut.left), gest.left);
            int right = Math.max(Math.max(bars.right, cut.right), gest.right);
            int bottom = Math.max(Math.max(bars.bottom, ime.bottom), gest.bottom);
            header.setPadding(p16 + left, p16 + top, p16 + right, p10);
            pages.setPadding(left, 0, right, 0);
            nav.setPadding(p12, p6, p12, p6 + bottom);
            int scrollPad = dp(16) + Math.max(gest.bottom, ime.bottom);
            for (int i = 0; i < pages.getChildCount(); i++) {
                View p = pages.getChildAt(i);
                if (p instanceof ScrollView) {
                    View content = ((ScrollView) p).getChildAt(0);
                    if (content != null) content.setPadding(content.getPaddingLeft(),
                            content.getPaddingTop(), content.getPaddingRight(), scrollPad);
                }
            }
            return ins;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /** 3 个顶层目的地：投屏（首页）/ 遥控 / 设置，符合 M3 导航条最少 3 项 */
    private void setupNavigation() {
        pageCast = findViewById(R.id.page_cast);
        pageRemote = findViewById(R.id.page_remote);
        pageSettings = findViewById(R.id.page_settings);
        navCast = findViewById(R.id.nav_cast);
        navRemote = findViewById(R.id.nav_remote);
        navSettings = findViewById(R.id.nav_settings);
        navCast.setOnClickListener(v -> selectTab(0));
        navRemote.setOnClickListener(v -> selectTab(1));
        navSettings.setOnClickListener(v -> selectTab(2));
    }

    private void selectTab(int idx) {
        pageCast.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        pageRemote.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        pageSettings.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        styleNav(idx == 0, R.id.ind_cast, R.id.icon_cast, R.id.label_cast,
                R.drawable.ic_cast_filled, R.drawable.ic_cast_outline);
        styleNav(idx == 1, R.id.ind_remote, R.id.icon_remote, R.id.label_remote,
                R.drawable.ic_remote_filled, R.drawable.ic_remote_outline);
        styleNav(idx == 2, R.id.ind_settings, R.id.icon_settings, R.id.label_settings,
                R.drawable.ic_settings_filled, R.drawable.ic_settings_outline);
    }

    /** filled 图标 + 56dp active indicator 只给当前目的地（M3 Expressive） */
    private void styleNav(boolean on, int indId, int iconId, int labelId,
                          int filled, int outlined) {
        View ind = findViewById(indId);
        ImageView icon = findViewById(iconId);
        TextView label = findViewById(labelId);
        ind.setBackgroundResource(on ? R.drawable.bg_nav_indicator
                : android.R.color.transparent);
        icon.setImageResource(on ? filled : outlined);
        icon.setColorFilter(on ? 0xFF7DD3FC : 0xFF94A3B8, PorterDuff.Mode.SRC_IN);
        label.setTextColor(on ? 0xFF7DD3FC : 0xFF94A3B8);
    }

    private static final String[] MODE_LABEL = {
        "单应用共享投屏 · 免 Shizuku", "后台虚拟屏 · 需 Shizuku", "整屏投屏 · 投当前主屏"};
    private static final String[] MODE_HINT = {
        "共享某个应用窗口，手机前台照常用别的软件",
        "shell 可信虚拟屏，代码内随时换应用",
        "投整个主屏，手机操作会同步到电视"};
    /** 按 Capability 裁剪：本系统给不了的能力不出现在选项里（依据 scrcpy issue 与真机日志）。 */
    private String[] modes() {
        return Capability.backgroundDisplayLikely()
                ? new String[]{"share", "app", "screen"}
                : new String[]{"share", "screen"};
    }

    private String currentMode() {
        if (rbShare != null && rbShare.isChecked()) return "share";
        if (rbScreen != null && rbScreen.isChecked()) return "screen";
        return "app";
    }

    private int modeIdx(String m) {
        String[] ms = modes();
        for (int i = 0; i < ms.length; i++) if (ms[i].equals(m)) return i;
        return 0;
    }

    private int labelIdx(String m) {
        String[] all = {"share", "app", "screen"};
        for (int i = 0; i < all.length; i++) if (all[i].equals(m)) return i;
        return 0;
    }

    private void applyMode(String m) {
        int i = modeIdx(m);
        rbShare.setChecked(i == 0);
        rbApp.setChecked(i == 1);
        rbScreen.setChecked(i == 2);
        tvMode.setText(MODE_LABEL[labelIdx(m)]);
        tvChain.setText("链路：" + MODE_HINT[labelIdx(m)]);
    }

    private void cycleMode() {
        String[] ms = modes();
        int next = (modeIdx(currentMode()) + 1) % ms.length;
        applyMode(ms[next]);
        Config.saveSettings(this, spRes.getSelectedItemPosition(), spFps.getSelectedItemPosition(),
                spBit.getSelectedItemPosition(), cbAudio.isChecked(), ms[next]);
        toast("已切到：" + MODE_LABEL[labelIdx(ms[next])]);
    }

    private void setupSpinners() {
        spRes.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                Starter.RES_LABEL));
        spFps.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                Starter.FPS_LABEL));
        spBit.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                Starter.BIT_LABEL));
    }

    private void setupLists() {
        tvAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
        lvTv.setAdapter(tvAdapter);
        lvTv.setOnItemClickListener((p, v, pos, id) -> {
            String ip = new ArrayList<>(tvs.keySet()).get(pos);
            String[] d = tvs.get(ip);
            if (d == null) return;
            chosenIp = ip; chosenName = d[0]; chosenCode = d[1];
            etIp.setText(ip); etCode.setText(chosenCode);
            Config.saveTv(this, chosenName, chosenIp, chosenCode);
            toast("已选择：" + chosenName);
        });

        appAdapter = new AppAdapter(this);
        lvApps.setAdapter(appAdapter);
        lvApps.setOnItemClickListener((p, v, pos, id) -> {
            AppEntry e = (AppEntry) appAdapter.getItem(pos);
            chosenApp = e;
            appAdapter.setSelected(pos);
            tvAppName.setText("已选 " + e.label);
            tvChain.setText("链路：已选 " + e.label + "，点【开始投屏】");
            if (CastService.isCasting()) {
                startService(Starter.switchTo(this, e.pkg, e.label, e.component));
                toast("电视已切换到 " + e.label);
            } else {
                toast("已选择 " + e.label + "，点开始投屏");
            }
        });
        loadApps();
    }

    private void restore() {
        etIp.setText(Config.lastHost(this));
        etCode.setText(Config.lastCode(this));
        chosenIp = Config.lastHost(this);
        chosenCode = Config.lastCode(this);
        chosenName = Config.lastTv(this);
        spRes.setSelection(Config.resIndex(this));
        spFps.setSelection(Config.fpsIndex(this));
        spBit.setSelection(Config.bitIndex(this));
        cbAudio.setChecked(Config.audio(this));
        String savedMode = Config.mode(this);
        if ("app".equals(savedMode) && !Capability.backgroundDisplayLikely()) {
            savedMode = "share";
            Config.saveSettings(this, spRes.getSelectedItemPosition(),
                    spFps.getSelectedItemPosition(), spBit.getSelectedItemPosition(),
                    cbAudio.isChecked(), "share");
        }
        applyMode(savedMode);
        refreshHero();
        String st = Config.lastState(this), dt = Config.lastDetail(this);
        tvStatus.setText(st);
        tvChip.setText("状态：" + st + (dt.isEmpty() ? "" : " · " + dt));
        String step = Config.lastStep(this);
        if (!step.isEmpty()) tvChain.setText("链路：" + step
                + (dt.isEmpty() ? "" : " · 上次结果：" + dt));
    }

    private void loadApps() {
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            Intent it = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> rs = pm.queryIntentActivities(it, 0);
            List<AppEntry> list = new ArrayList<>();
            for (ResolveInfo r : rs) {
                if (r.activityInfo == null || getPackageName().equals(r.activityInfo.packageName)) continue;
                String label = r.loadLabel(pm).toString();
                String comp = r.activityInfo.packageName + "/" + r.activityInfo.name;
                list.add(new AppEntry(label, r.activityInfo.packageName, comp, r.loadIcon(pm)));
            }
            final Collator cmp = Collator.getInstance(Locale.CHINA);
            Collections.sort(list, (a, b) -> cmp.compare(a.label, b.label));
            runOnUiThread(() -> appAdapter.setAll(list));
        }, "lancast-apps").start();
    }

    private void onTvFound(String name, String ip, String code) {
        if (ip == null || ip.isEmpty()) return;
        runOnUiThread(() -> {
            tvs.put(ip, new String[]{name, code});
            tvAdapter.clear();
            for (Map.Entry<String, String[]> e : tvs.entrySet())
                tvAdapter.add(e.getValue()[0] + "   ·   " + e.getKey());
            tvAdapter.notifyDataSetChanged();
            tvNet.setText("局域网发现 " + tvs.size() + " 台电视 · 点列表选择");
            if (etIp.getText().toString().isEmpty()) {
                chosenIp = ip; chosenCode = code; chosenName = name;
                etIp.setText(ip); etCode.setText(code);
                Config.saveTv(this, name, ip, code);
                refreshHero();
            }
        });
    }

    private void refreshPrivilege() {
        tvShizuku.setText(Privilege.describe());
    }

    private void shizukuGuide() {
        if (!Privilege.available()) {
            new AlertDialog.Builder(this)
                    .setTitle("后台独立屏需要 Shizuku")
                    .setMessage("手机装一个 Shizuku（免费开源），开启「开发者选项 → 无线调试」后按它提示启动，再回来点授权。\n\n只在【指定应用后台投屏】模式需要；【整屏投屏】模式无需它。")
                    .setPositiveButton("打开下载页", (d, w) -> startActivity(
                            new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))))
                    .setNegativeButton("稍后", null).show();
        } else if (!Privilege.hasPermission()) {
            new AlertDialog.Builder(this).setTitle("授权 Shizuku")
                    .setMessage("点击后会在 Shizuku 弹出授权框，选「始终允许」。")
                    .setPositiveButton("去授权", (d, w) -> Privilege.request(REQ_SHIZUKU))
                    .setNegativeButton("取消", null).show();
        } else {
            toast("Shizuku 已就绪，后台独立屏可用");
        }
    }

    private void startCast() {
        String host = etIp.getText().toString().trim();
        if (host.isEmpty()) host = chosenIp;
        String code = etCode.getText().toString().trim();
        if (code.isEmpty()) code = chosenCode;
        if (host.isEmpty()) { toast("先选电视或手动填 IP"); return; }
        if (chosenApp == null && appAdapter.getCount() > 0)
            chosenApp = (AppEntry) appAdapter.getItem(0);
        if (chosenApp == null) { toast("应用列表还在加载"); return; }

        String mode = currentMode();
        boolean audio = cbAudio.isChecked() && !"app".equals(mode);
        Config.saveSettings(this, spRes.getSelectedItemPosition(), spFps.getSelectedItemPosition(),
                spBit.getSelectedItemPosition(), audio, mode);
        Config.saveTv(this, chosenName == null ? "电视" : chosenName, host, code);

        Privilege.ensure();
        if ("app".equals(mode) && !Privilege.hasPermission()) {
            final String finalHost = host, finalCode = code;
            new AlertDialog.Builder(this)
                    .setTitle("还差一步：Shizuku 授权")
                    .setMessage("「指定应用后台投屏」要借 shell 身份把应用放到手机里一块看不见的独立屏上，这样你才能边刷手机边让电视播。\n\n点【去授权】装好并授权；也可以改用「整屏投屏」先体验。")
                    .setPositiveButton("去授权", (d, w) -> shizukuGuide())
                    .setNeutralButton("仍要尝试", (d, w) -> doStart(finalHost, finalCode, mode, audio))
                    .setNegativeButton("取消", null).show();
            return;
        }
        final String startHost = host, startCode = code;
        if ("app".equals(mode) && !Capability.backgroundDisplayLikely()) {
            new AlertDialog.Builder(this)
                    .setTitle("这个模式在当前系统用不了")
                    .setMessage(Capability.reason()
                            + "。\n\n【单应用共享投屏】是系统正规入口，免 Shizuku、手机前台照常用，能直接投到电视。")
                    .setPositiveButton("改用单应用共享并投屏", (d, w) -> {
                        RuntimeLog.event("UI", "app 模式在 API>=35 被拦截，自动降级 share");
                        applyMode("share");
                        Config.saveSettings(this, spRes.getSelectedItemPosition(),
                                spFps.getSelectedItemPosition(), spBit.getSelectedItemPosition(),
                                cbAudio.isChecked(), "share");
                        doStart(startHost, startCode, "share", cbAudio.isChecked());
                    })
                    .setNegativeButton("取消", null).show();
            return;
        }
        doStart(host, code, mode, audio);
    }

    private void doStart(String host, String code, String mode, boolean audio) {
        pendingStart = Starter.build(this, host, code, mode,
                chosenApp.pkg, chosenApp.label, chosenApp.component, audio, null);
        boolean needProjection = "share".equals(mode) || "screen".equals(mode);
        if (needProjection) {
            // 系统共享框是 Android 14+ 官方「只共享单个应用、可同时运行多个应用」的正规入口，
            // 不是走错路。把下一步说清楚，用户才不会以为是投屏失败。
            String pick = "share".equals(mode)
                    ? "接下来在系统框里选【共享某个应用】，并选中「" + chosenApp.label
                      + "」。\n\n选好后手机前台可以照常刷别的软件，电视只播这个应用的画面。"
                    : "接下来在系统框里选【共享整个屏幕】。\n\n注意：整屏模式会把手机上的操作同步到电视。";
            new AlertDialog.Builder(this)
                    .setTitle("系统共享授权（下一步）")
                    .setMessage(pick)
                    .setPositiveButton("知道了，去选择", (d, w) -> {
                        try { startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION); }
                        catch (Exception e) { toast("无法申请共享权限：" + e.getMessage()); }
                    })
                    .setNegativeButton("取消", null).show();
        } else {
            launch();
        }
    }

    private void launch() {
        if (pendingStart == null) return;
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(pendingStart);
        else startService(pendingStart);
        tvStatus.setText("正在连接");
        tvChip.setText("状态：正在连接电视…");
        pendingStart = null;
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJECTION) {
            if (res == RESULT_OK && data != null) {
                pendingStart.putExtra("projection_data", data);
                launch();
            } else toast("已取消录屏授权");
        } else if (req == LogExport.REQ_SAVE_AS) {
            if (res == RESULT_OK && data != null && data.getData() != null)
                toast(LogExport.writeTo(this, data.getData()) ? "已另存为日志" : "另存失败");
        }
    }

    /** 未投屏时遥控控件明确置灰、不可点；反馈由触摸板一次 toast + 服务端节流提示给出。 */
    private void setRemoteEnabled(boolean on) {
        View pad = findViewById(R.id.touch_pad);
        if (pad != null) pad.setAlpha(on ? 1f : 0.45f);
        ViewGroup g = findViewById(R.id.grid_keys);
        if (g != null) for (int i = 0; i < g.getChildCount(); i++) g.getChildAt(i).setEnabled(on);
    }

    /** 连接状态卡：六步结果 + 失败原因 + 可点的下一步动作（W5 状态可回读）。 */
    private void refreshLink() {
        if (tvLink == null) return;
        tvLink.setText(CastState.summary(this));
        ProgressBar pb = findViewById(R.id.pb_link);
        if (pb != null) pb.setProgress(Math.round(CastState.progress() * 100));
        String ad = CastState.userMessage()[1];
        if (ad.isEmpty()) { btnLinkFix.setVisibility(View.GONE); return; }
        btnLinkFix.setVisibility(View.VISIBLE);
        if (ad.contains("切回单应用共享")) btnLinkFix.setText("一键修复：切回单应用共享");
        else if (ad.contains("拉取电视日志")) btnLinkFix.setText("拉取电视日志 · 带回电视端异常");
        else btnLinkFix.setText("按建议重试一次");
    }

    private void onLinkFix() {
        String ad = CastState.userMessage()[1];
        RuntimeLog.event("UI", "点击状态卡修复按钮 advice=" + ad);
        if (ad.contains("切回单应用共享")) {
            applyMode("share");
            Config.saveSettings(this, spRes.getSelectedItemPosition(),
                    spFps.getSelectedItemPosition(), spBit.getSelectedItemPosition(),
                    cbAudio.isChecked(), "share");
            toast("已切回【单应用共享投屏】，点【开始投屏】即可");
            btnLinkFix.setVisibility(View.GONE);
        } else if (ad.contains("拉取电视日志")) {
            startService(new Intent(this, CastService.class)
                    .setAction(CastService.ACTION_GET_LOGS));
            toast("正在拉取电视日志…看首页连接状态卡");
        } else {
            startCast();
        }
    }

    private void refreshLogInfo() {
        if (tvLogInfo == null) return;
        String tv = RuntimeLog.tvLog(this);
        int tvBytes = tv == null ? 0 : tv.getBytes().length;
        tvLogInfo.setText("手机日志 " + RuntimeLog.lineCount() + " 行 · 电视日志 "
                + (tvBytes == 0 ? "未接收" : tvBytes / 1024 + " KB（已落盘）")
                + " · 最后状态 " + Config.lastState(this));
    }

    private void askPermissions() {
        java.util.List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                   != PackageManager.PERMISSION_GRANTED)
            p.add(android.Manifest.permission.POST_NOTIFICATIONS);
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED)
            p.add(android.Manifest.permission.RECORD_AUDIO);
        if (!p.isEmpty()) requestPermissions(p.toArray(new String[0]), REQ_PERM);
    }

    @Override protected void onResume() {
        super.onResume();
        if (Build.VERSION.SDK_INT >= 33)
            registerReceiver(statusReceiver, new IntentFilter(CastService.ACTION_STATUS),
                    Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(statusReceiver, new IntentFilter(CastService.ACTION_STATUS));
        String st = Config.lastState(this), dt = Config.lastDetail(this);
        if (!CastService.isCasting()) {
            tvStatus.setText(st);
            tvChip.setText("状态：" + st + (dt.isEmpty() ? "" : " · " + dt));
        }
        boolean casting = CastService.isCasting();
        btnStart.setEnabled(!casting);
        btnStop.setEnabled(casting);
        btnStart.setAlpha(!casting ? 1f : 0.5f);
        btnStop.setAlpha(casting ? 1f : 0.5f);
        cardKeys.setAlpha(casting ? 1f : 0.6f);
        setRemoteEnabled(casting);
        refreshLogInfo();
        refreshLink();
    }

    @Override protected void onPause() {
        try { unregisterReceiver(statusReceiver); } catch (Exception ignored) {}
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (discovery != null) discovery.stop();
        super.onDestroy();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
