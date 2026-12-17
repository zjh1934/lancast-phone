package com.lancast.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 手机端主界面：Shizuku 状态 → 选电视 → 点一个应用就投过去（再点别的应用就切换）。 */
public class MainActivity extends Activity implements RelayClient.Listener {
    private static final int COLS = 4;
    private static final int C_BG = 0xFF0B1030;
    private static final int C_CARD = 0xFF151B45;
    private static final int C_ACCENT = 0xFF4C6FFF;
    private static final int C_GREEN = 0xFF2EE6A6;
    private static final int C_RED = 0xFFFF6B6B;
    private static final int C_YELLOW = 0xFFFFD166;
    private static final int C_SUB = 0xFF9AA4D6;

    private static final class AppItem {
        String pkg;
        String label;
        Drawable icon;
    }

    private static final class Holder {
        final ImageView icon;
        final TextView label;

        Holder(ImageView i, TextView l) {
            icon = i;
            label = l;
        }
    }

    private RelayClient client;
    private LinearLayout header;
    private TextView tvShizuku;
    private Button btnShizuku;
    private LinearLayout tvBox;
    private TextView tvHint;
    private LinearLayout castBar;
    private TextView castText;
    private TextView errText;
    private TextView setQuality;
    private TextView setAudio;
    private TextView setRestart;
    private EditText search;
    private RowAdapter adapter;

    private final List<AppItem> allApps = new ArrayList<AppItem>();
    private final List<AppItem> shown = new ArrayList<AppItem>();
    private List<Discovery.Tv> tvs = new ArrayList<Discovery.Tv>();
    private String selHost;
    private String selName = "电视";
    private int selPort = Proto.TV_PORT;
    private boolean pinPrompting;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        client = RelayClient.get(this);
        client.init();

        selHost = Prefs.lastHost(this);
        selName = Prefs.lastName(this);
        selPort = Prefs.lastPort(this);

        ListView lv = new ListView(this);
        lv.setBackgroundColor(C_BG);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setSelector(new ColorDrawable(Color.TRANSPARENT));
        lv.setVerticalScrollBarEnabled(false);
        buildHeader();
        lv.addHeaderView(header, null, false);
        adapter = new RowAdapter();
        lv.setAdapter(adapter);
        setContentView(lv);

        requestPerms();
        loadApps();
        scanTvs();
    }

    @Override
    protected void onResume() {
        super.onResume();
        client.addListener(this);
        client.refresh();
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        client.removeListener(this);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        loadApps();
    }

    @Override
    public void onChanged() {
        render();
    }

    // ---------------------------------------------------------------- UI 构建

    private void buildHeader() {
        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(16), dp(24), dp(16), dp(8));

        header.addView(label("后台投屏", 26, Color.WHITE, true));
        TextView sub = label("把手机里的某个 App 放到后台虚拟屏上运行，并投到电视；手机前台照常使用", 13, C_SUB, false);
        sub.setPadding(0, dp(2), 0, dp(14));
        header.addView(sub);

        LinearLayout sz = card();
        tvShizuku = label("", 14, Color.WHITE, false);
        sz.addView(tvShizuku);
        btnShizuku = button("授权", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onShizukuButton();
            }
        });
        sz.addView(btnShizuku);
        header.addView(sz);

        LinearLayout tvCard = card();
        tvCard.addView(label("电视", 16, Color.WHITE, true));
        tvHint = label("", 12, C_SUB, false);
        tvCard.addView(tvHint);
        tvBox = new LinearLayout(this);
        tvBox.setOrientation(LinearLayout.VERTICAL);
        tvCard.addView(tvBox);
        LinearLayout tvBtns = new LinearLayout(this);
        tvBtns.setOrientation(LinearLayout.HORIZONTAL);
        tvBtns.setPadding(0, dp(8), 0, 0);
        tvBtns.addView(button("重新搜索", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scanTvs();
            }
        }));
        tvBtns.addView(button("手动输入 IP", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askManualIp();
            }
        }));
        tvCard.addView(tvBtns);
        header.addView(tvCard);

        castBar = card();
        castBar.setVisibility(View.GONE);
        castText = label("", 14, Color.WHITE, false);
        castBar.addView(castText);
        LinearLayout cb = new LinearLayout(this);
        cb.setOrientation(LinearLayout.HORIZONTAL);
        cb.setPadding(0, dp(8), 0, 0);
        cb.addView(button("遥控 / 预览", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, RemoteActivity.class));
            }
        }));
        cb.addView(button("停止投屏", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                client.stopCast();
            }
        }));
        castBar.addView(cb);
        header.addView(castBar);

        errText = label("", 13, C_RED, false);
        errText.setVisibility(View.GONE);
        errText.setPadding(dp(4), 0, dp(4), dp(10));
        header.addView(errText);

        LinearLayout set = card();
        set.addView(label("设置（下次开始投屏时生效）", 14, Color.WHITE, true));
        setQuality = settingRow(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickQuality();
            }
        });
        set.addView(setQuality);
        setAudio = settingRow(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAudio();
            }
        });
        set.addView(setAudio);
        setRestart = settingRow(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setRestart(MainActivity.this, !Prefs.restart(MainActivity.this));
                renderSettings();
            }
        });
        set.addView(setRestart);
        TextView log = settingRow(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLog();
            }
        });
        log.setText("诊断日志（出问题时点这里，可复制）  ›");
        set.addView(log);
        header.addView(set);

        search = new EditText(this);
        search.setHint("搜索应用");
        search.setHintTextColor(C_SUB);
        search.setTextColor(Color.WHITE);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setBackground(round(C_CARD, 12));
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, 0, 0, dp(6));
        header.addView(search, slp);
    }

    private TextView settingRow(View.OnClickListener l) {
        TextView t = label("", 13, 0xFFD9DEFF, false);
        t.setPadding(0, dp(10), 0, dp(4));
        t.setOnClickListener(l);
        return t;
    }

    private TextView label(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.setBackground(round(C_CARD, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        c.setLayoutParams(lp);
        return c;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setBackground(round(C_ACCENT, 10));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        lp.setMargins(0, dp(6), dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private Drawable pressBg() {
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed}, round(0x33FFFFFF, 12));
        sl.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return sl;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    // ---------------------------------------------------------------- 状态渲染

    private void render() {
        switch (client.shizukuState()) {
            case RelayClient.SZ_READY:
                if (client.isRelayReady()) {
                    tvShizuku.setText("● Shizuku 已就绪");
                    tvShizuku.setTextColor(C_GREEN);
                } else {
                    tvShizuku.setText("● Shizuku 已授权，正在启动中继服务…");
                    tvShizuku.setTextColor(C_YELLOW);
                }
                btnShizuku.setVisibility(View.GONE);
                break;
            case RelayClient.SZ_NEED_PERM:
                tvShizuku.setText("● Shizuku 运行中，需要授权给本应用");
                tvShizuku.setTextColor(C_YELLOW);
                btnShizuku.setText("授权");
                btnShizuku.setVisibility(View.VISIBLE);
                break;
            case RelayClient.SZ_OLD:
                tvShizuku.setText("● Shizuku 版本过旧，请先更新 Shizuku");
                tvShizuku.setTextColor(C_RED);
                btnShizuku.setVisibility(View.GONE);
                break;
            default:
                tvShizuku.setText("● Shizuku 没有运行：请先打开 Shizuku 并启动它");
                tvShizuku.setTextColor(C_RED);
                btnShizuku.setText("打开 Shizuku");
                btnShizuku.setVisibility(View.VISIBLE);
                break;
        }

        int st = client.castState;
        boolean active = st == RelayService.ST_CONNECTING || st == RelayService.ST_CASTING;
        castBar.setVisibility(active ? View.VISIBLE : View.GONE);
        if (active) {
            String head = (st == RelayService.ST_CASTING ? "● 正在投屏：" : "○ 正在启动：") + client.castLabel
                    + "  →  " + client.castTvName;
            castText.setText(st == RelayService.ST_CONNECTING ? head + "\n" + client.castMsg : head);
            castText.setTextColor(st == RelayService.ST_CASTING ? C_GREEN : C_YELLOW);
        }
        boolean err = st == RelayService.ST_ERROR && client.castMsg.length() > 0;
        errText.setVisibility(err ? View.VISIBLE : View.GONE);
        if (err) {
            errText.setText("投屏失败：" + client.castMsg);
        }
        if (st == RelayService.ST_PIN && !pinPrompting && client.castTvHost != null) {
            Prefs.setPin(this, client.castTvHost, "");
            askPin(client.castTvHost, new Runnable() {
                @Override
                public void run() {
                    client.retryLast();
                }
            });
        }
        renderSettings();
        adapter.notifyDataSetChanged();
    }

    private void renderSettings() {
        setQuality.setText("画质　" + Prefs.QUALITY_NAMES[Prefs.quality(this)] + "  ›");
        setAudio.setText("声音　" + Prefs.AUDIO_NAMES[Prefs.audio(this)] + "  ›");
        setRestart.setText("投屏前重启该应用（推荐）　" + (Prefs.restart(this) ? "开" : "关")
                + "\n保证应用在后台屏幕里重新启动，而不是留在手机前台");
    }

    private void renderTvs() {
        tvBox.removeAllViews();
        if (tvs.isEmpty()) {
            tvHint.setText("没有发现电视：请确认电视端已打开、与手机在同一个 Wi-Fi，或点「手动输入 IP」");
        } else {
            tvHint.setText("点选一台电视（首次连接需输入电视屏幕上显示的配对码）");
        }
        for (final Discovery.Tv t : tvs) {
            boolean sel = t.host.equals(selHost);
            TextView row = label(t.name + "    " + t.host, 15, Color.WHITE, false);
            row.setBackground(round(sel ? C_ACCENT : 0xFF222A5E, 10));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(6), 0, 0);
            row.setLayoutParams(lp);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTv(t);
                }
            });
            tvBox.addView(row);
        }
    }

    // ---------------------------------------------------------------- 电视

    private void scanTvs() {
        tvHint.setText("正在搜索局域网里的电视…");
        Discovery.scan(this, new Discovery.Callback() {
            @Override
            public void onResult(final List<Discovery.Tv> list) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        tvs = new ArrayList<Discovery.Tv>(list);
                        String lh = Prefs.lastHost(MainActivity.this);
                        if (lh != null) {
                            boolean has = false;
                            for (Discovery.Tv t : tvs) {
                                if (t.host.equals(lh)) {
                                    has = true;
                                }
                            }
                            if (!has) {
                                Discovery.Tv t = new Discovery.Tv();
                                t.host = lh;
                                t.name = Prefs.lastName(MainActivity.this) + "（上次使用）";
                                t.port = Prefs.lastPort(MainActivity.this);
                                tvs.add(t);
                            }
                        }
                        if (selHost == null && tvs.size() == 1) {
                            Discovery.Tv t = tvs.get(0);
                            selHost = t.host;
                            selName = t.name;
                            selPort = t.port;
                        }
                        renderTvs();
                    }
                });
            }
        });
    }

    private void selectTv(Discovery.Tv t) {
        if (client.isCasting() && !t.host.equals(selHost)) {
            client.stopCast();
        }
        selHost = t.host;
        selName = t.name;
        selPort = t.port;
        Prefs.setLast(this, selHost, selName, selPort);
        renderTvs();
        if (Prefs.pin(this, selHost).length() == 0) {
            askPin(selHost, null);
        }
    }

    private void askManualIp() {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setHint("例如 192.168.1.23");
        String last = Prefs.lastHost(this);
        if (last != null) {
            et.setText(last);
        }
        new AlertDialog.Builder(this).setTitle("输入电视 IP（电视待机界面上有）").setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String ip = et.getText().toString().trim();
                        if (ip.length() == 0) {
                            return;
                        }
                        Discovery.Tv t = new Discovery.Tv();
                        t.host = ip;
                        t.name = "电视";
                        t.port = Proto.TV_PORT;
                        for (Discovery.Tv o : tvs) {
                            if (o.host.equals(ip)) {
                                t = o;
                            }
                        }
                        if (!tvs.contains(t)) {
                            tvs.add(t);
                        }
                        selectTv(t);
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void askPin(final String host, final Runnable after) {
        pinPrompting = true;
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setHint("6 位配对码");
        final boolean[] ok = new boolean[1];
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle("输入电视屏幕上显示的配对码").setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String p = et.getText().toString().trim();
                        if (p.length() > 0) {
                            ok[0] = true;
                            Prefs.setPin(MainActivity.this, host, p);
                            if (after != null) {
                                after.run();
                            }
                        }
                    }
                }).setNegativeButton("取消", null).create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                pinPrompting = false;
                if (!ok[0]) {
                    client.acknowledge();
                }
            }
        });
        dlg.show();
    }

    // ---------------------------------------------------------------- 设置

    private void pickQuality() {
        new AlertDialog.Builder(this).setTitle("画质（电视性能一般就选流畅/标准）")
                .setSingleChoiceItems(Prefs.QUALITY_NAMES, Prefs.quality(this), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Prefs.setQuality(MainActivity.this, which);
                        d.dismiss();
                        renderSettings();
                    }
                }).show();
    }

    private void pickAudio() {
        new AlertDialog.Builder(this).setTitle("声音")
                .setSingleChoiceItems(Prefs.AUDIO_NAMES, Prefs.audio(this), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Prefs.setAudio(MainActivity.this, which);
                        d.dismiss();
                        renderSettings();
                    }
                }).show();
    }

    private void showLog() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String log = client.fetchLog();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        TextView t = new TextView(MainActivity.this);
                        t.setText(log);
                        t.setTextSize(11);
                        t.setTextIsSelectable(true);
                        t.setPadding(dp(14), dp(10), dp(14), dp(10));
                        ScrollView sc = new ScrollView(MainActivity.this);
                        sc.addView(t);
                        new AlertDialog.Builder(MainActivity.this).setTitle("诊断日志").setView(sc)
                                .setPositiveButton("复制", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int which) {
                                        ClipboardManager cm = (ClipboardManager) getSystemService(
                                                Context.CLIPBOARD_SERVICE);
                                        if (cm != null) {
                                            cm.setPrimaryClip(ClipData.newPlainText("lancast-log", log));
                                            toast("已复制");
                                        }
                                    }
                                }).setNegativeButton("关闭", null).show();
                    }
                });
            }
        }).start();
    }

    private void requestPerms() {
        if (Build.VERSION.SDK_INT < 23 || Prefs.permAsked(this)) {
            return;
        }
        Prefs.setPermAsked(this);
        try {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS",
                    "com.android.permission.GET_INSTALLED_APPS"}, 10);
        } catch (Throwable ignored) {
        }
    }

    private void onShizukuButton() {
        if (client.shizukuState() == RelayClient.SZ_NEED_PERM) {
            client.requestPermission();
            return;
        }
        Intent i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (i != null) {
            startActivity(i);
        } else {
            toast("没有找到 Shizuku，请先安装并启动 Shizuku");
        }
    }

    // ---------------------------------------------------------------- 应用列表

    private void loadApps() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                PackageManager pm = getPackageManager();
                Intent q = new Intent(Intent.ACTION_MAIN);
                q.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> ris = pm.queryIntentActivities(q, 0);
                final List<AppItem> list = new ArrayList<AppItem>();
                Set<String> seen = new HashSet<String>();
                for (ResolveInfo ri : ris) {
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(getPackageName()) || !seen.add(pkg)) {
                        continue;
                    }
                    AppItem a = new AppItem();
                    a.pkg = pkg;
                    a.label = String.valueOf(ri.loadLabel(pm));
                    a.icon = ri.loadIcon(pm);
                    list.add(a);
                }
                final Collator col = Collator.getInstance(Locale.CHINA);
                Collections.sort(list, new Comparator<AppItem>() {
                    @Override
                    public int compare(AppItem x, AppItem y) {
                        return col.compare(x.label, y.label);
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        allApps.clear();
                        allApps.addAll(list);
                        applyFilter();
                    }
                });
            }
        }).start();
    }

    private void applyFilter() {
        String k = search == null ? "" : search.getText().toString().trim().toLowerCase(Locale.getDefault());
        shown.clear();
        for (AppItem a : allApps) {
            if (k.length() == 0 || a.label.toLowerCase(Locale.getDefault()).contains(k)
                    || a.pkg.toLowerCase(Locale.getDefault()).contains(k)) {
                shown.add(a);
            }
        }
        adapter.notifyDataSetChanged();
    }

    private void onAppClick(final AppItem a) {
        if (client.shizukuState() != RelayClient.SZ_READY) {
            toast("请先完成 Shizuku 授权");
            return;
        }
        if (!client.isRelayReady()) {
            toast("中继服务还在启动，请稍后再试");
            return;
        }
        if (client.isCasting()) {
            client.switchApp(a.pkg, a.label); // 已在投屏：直接切换成这个应用
            return;
        }
        if (selHost == null) {
            toast("请先在上方选择一台电视");
            return;
        }
        if (Prefs.pin(this, selHost).length() == 0) {
            askPin(selHost, new Runnable() {
                @Override
                public void run() {
                    client.startCast(selHost, selPort, selName, a.pkg, a.label);
                }
            });
            return;
        }
        client.startCast(selHost, selPort, selName, a.pkg, a.label);
    }

    private View makeCell() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(dp(4), dp(10), dp(4), dp(8));
        ImageView iv = new ImageView(this);
        c.addView(iv, new LinearLayout.LayoutParams(dp(50), dp(50)));
        TextView tv = new TextView(this);
        tv.setTextSize(11);
        tv.setTextColor(Color.WHITE);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(0, dp(6), 0, 0);
        c.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        c.setTag(new Holder(iv, tv));
        return c;
    }

    private void bindCell(View cell, final AppItem a) {
        Holder h = (Holder) cell.getTag();
        cell.setVisibility(View.VISIBLE);
        h.icon.setImageDrawable(a.icon);
        h.label.setText(a.label);
        boolean cur = a.pkg.equals(client.castPkg);
        cell.setBackground(cur ? round(0x552EE6A6, 12) : pressBg());
        cell.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onAppClick(a);
            }
        });
    }

    private final class RowAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return (shown.size() + COLS - 1) / COLS;
        }

        @Override
        public Object getItem(int position) {
            return null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int row, View convertView, ViewGroup parent) {
            LinearLayout r = (LinearLayout) convertView;
            if (r == null) {
                r = new LinearLayout(MainActivity.this);
                r.setOrientation(LinearLayout.HORIZONTAL);
                r.setPadding(dp(10), 0, dp(10), 0);
                for (int i = 0; i < COLS; i++) {
                    r.addView(makeCell(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
            }
            for (int c = 0; c < COLS; c++) {
                View cell = r.getChildAt(c);
                int idx = row * COLS + c;
                if (idx < shown.size()) {
                    bindCell(cell, shown.get(idx));
                } else {
                    cell.setVisibility(View.INVISIBLE);
                    cell.setOnClickListener(null);
                }
            }
            return r;
        }
    }
}
