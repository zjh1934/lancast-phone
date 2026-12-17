package com.lancast.phone;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class AppAdapter extends BaseAdapter {
    private final LayoutInflater inf;
    private List<AppEntry> all = new ArrayList<>();
    private List<AppEntry> shown = new ArrayList<>();
    private int selected = -1;

    public void setSelected(int p) { selected = p; notifyDataSetChanged(); }

    public AppAdapter(Context c) { inf = LayoutInflater.from(c); }

    public void setAll(List<AppEntry> list) {
        all = new ArrayList<>(list);
        filter("");
    }

    public void filter(String q) {
        String s = q == null ? "" : q.trim().toLowerCase();
        shown = new ArrayList<>();
        for (AppEntry e : all) {
            if (s.isEmpty() || e.label.toLowerCase().contains(s) || e.pkg.toLowerCase().contains(s))
                shown.add(e);
        }
        notifyDataSetChanged();
    }

    @Override public int getCount() { return shown.size(); }
    @Override public Object getItem(int p) { return shown.get(p); }
    @Override public long getItemId(int p) { return p; }

    @Override public View getView(int p, View v, ViewGroup parent) {
        if (v == null) v = inf.inflate(R.layout.item_app, parent, false);
        AppEntry e = shown.get(p);
        ((ImageView) v.findViewById(R.id.iv_icon)).setImageDrawable(e.icon);
        ((TextView) v.findViewById(R.id.tv_name)).setText(e.label);
        ((TextView) v.findViewById(R.id.tv_pkg)).setText(e.pkg);
        v.setBackgroundColor(p == selected ? 0x1F38BDF8 : 0x00000000);
        ((TextView) v.findViewById(R.id.tv_name)).setTextColor(
                p == selected ? 0xFF7DD3FC : 0xFFE2E8F0);
        return v;
    }
}
