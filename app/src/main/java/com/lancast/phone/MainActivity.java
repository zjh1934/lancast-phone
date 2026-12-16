package com.lancast.phone;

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
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ListView;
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

    private TextView tvNet, tvShizuku, tvStatus;
    private EditText etIp, etCode, etSearch;
    private ListView lvTv, lvApps;
    private Spinner spRes, spFps, spBit;
    private RadioButton rbApp, rbScreen;
    private CheckBox cbAudio;
    private Button btnStart, btnStop, btnShizuku, btnManual;
    private View cardKeys, pageCast, pageQuality, pageRemote;
    private Button tabCast, tabQuality, tabRemote;

    private ArrayAdapter<String> tvAdapter;
    private AppAdapter appAdapter;
    private final Map<String, String[]> tvs = new LinkedHashMap<>(); // ip -> {name, code}
    private String chosenIp, chosenCode, chosenName;
    private AppEntry chosenApp;
    private Intent pendingStart;
    private Discovery discovery;
    private MediaProjectionManager mpm;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            tvStatus.setText("状态：" + i.getStringExtra("state")
                    + (i.getStringExtra("detail") == null || i.getStringExtra("detail").isEmpty()
                       ? "" : " · " + i.getStringExtra("detail")));
            btnStart.setEnabled(!CastService.isCasting());
            btnStop.setEnabled(CastService.isCasting());
            cardKeys.setAlpha(CastService.isCasting() ? 1f : 0.6f);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        bindViews();
        setupSpinners();
        setupLists();
        restore();
        Privilege.init(this);
        discovery = new Discovery(this, this::onTvFound);
        discovery.start();
        askPermissions();
        refreshPrivilege();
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
        etIp = findViewById(R.id.et_ip);
        etCode = findViewById(R.id.et_code);
        etSearch = findViewById(R.id.et_search);
        lvTv = findViewById(R.id.lv_tv);
        lvApps = findViewById(R.id.lv_apps);
        spRes = findViewById(R.id.sp_res);
        spFps = findViewById(R.id.sp_fps);
        spBit = findViewById(R.id.sp_bit);
        rbApp = findViewById(R.id.rb_app);
        rbScreen = findViewById(R.id.rb_screen);
        cbAudio = findViewById(R.id.cb_audio);
        btnStart = findViewById(R.id.btn_start);
        btnStop = findViewById(R.id.btn_stop);
        btnShizuku = findViewById(R.id.btn_shizuku);
        btnManual = findViewById(R.id.btn_manual);
        cardKeys = findViewById(R.id.card_keys);

        btnStart.setOnClickListener(v -> startCast());
        btnStop.setOnClickListener(v -> startService(new Intent(this, CastService.class)
                .setAction(CastService.ACTION_STOP)));
        btnShizuku.setOnClickListener(v -> shizukuGuide());
        btnManual.setOnClickListener(v -> {
            chosenIp = etIp.getText().toString().trim();
            chosenCode = etCode.getText().toString().trim();
            chosenName = "手动电视";
            if (chosenIp.isEmpty()) { toast("请填电视 IP"); return; }
            Config.saveTv(this, chosenName, chosenIp, chosenCode);
            toast("已设定：" + chosenIp);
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
        setupTabs();
    }

    /** 小屏不堆长页：核心操作、画质、遥控各占一页，底部操作栏与状态栏常驻 */
    private void setupTabs() {
        pageCast = findViewById(R.id.page_cast);
        pageQuality = findViewById(R.id.page_quality);
        pageRemote = findViewById(R.id.page_remote);
        tabCast = findViewById(R.id.tab_cast);
        tabQuality = findViewById(R.id.tab_quality);
        tabRemote = findViewById(R.id.tab_remote);
        tabCast.setOnClickListener(v -> selectTab(0));
        tabQuality.setOnClickListener(v -> selectTab(1));
        tabRemote.setOnClickListener(v -> selectTab(2));
    }

    private void selectTab(int idx) {
        pageCast.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        pageQuality.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        pageRemote.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        styleTab(tabCast, idx == 0);
        styleTab(tabQuality, idx == 1);
        styleTab(tabRemote, idx == 2);
    }

    private void styleTab(Button b, boolean on) {
        b.setBackgroundResource(on ? R.drawable.bg_primary : R.drawable.bg_key);
        b.setTextColor(on ? 0xFF04121F : 0xFF94A3B8);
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
        if ("screen".equals(Config.mode(this))) rbScreen.setChecked(true);
        else rbApp.setChecked(true);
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
            runOnUiThread(() -> {
                appAdapter.setAll(list);
                tvStatus.setText("已找到 " + list.size() + " 个可投屏应用");
            });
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

        String mode = rbApp.isChecked() ? "app" : "screen";
        boolean audio = cbAudio.isChecked();
        Config.saveSettings(this, spRes.getSelectedItemPosition(), spFps.getSelectedItemPosition(),
                spBit.getSelectedItemPosition(), audio, mode);
        Config.saveTv(this, chosenName == null ? "电视" : chosenName, host, code);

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
        doStart(host, code, mode, audio);
    }

    private void doStart(String host, String code, String mode, boolean audio) {
        pendingStart = Starter.build(this, host, code, mode,
                chosenApp.pkg, chosenApp.label, chosenApp.component, audio, null);
        boolean needProjection = "screen".equals(mode) || audio;
        if (needProjection) {
            try { startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION); }
            catch (Exception e) { toast("无法申请录屏权限：" + e.getMessage()); }
        } else {
            launch();
        }
    }

    private void launch() {
        if (pendingStart == null) return;
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(pendingStart);
        else startService(pendingStart);
        tvStatus.setText("状态：正在连接电视…");
        pendingStart = null;
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJECTION) {
            if (res == RESULT_OK && data != null) {
                pendingStart.putExtra("projection_data", data);
                launch();
            } else toast("已取消录屏授权");
        }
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
        btnStart.setEnabled(!CastService.isCasting());
        btnStop.setEnabled(CastService.isCasting());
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
