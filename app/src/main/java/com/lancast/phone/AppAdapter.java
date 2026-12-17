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

/** 宫格应用选择器：图标 + 应用名，点一下就决定电视放什么（投屏中即换台）。 */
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
        if (v == null) v = inf.inflate(R.layout.item_app_grid, parent, false);
        AppEntry e = shown.get(p);
        ((ImageView) v.findViewById(R.id.iv_icon)).setImageDrawable(e.icon);
        TextView name = v.findViewById(R.id.tv_name);
        name.setText(e.label);
        name.setTextColor(p == selected ? 0xFF7DD3FC : 0xFFE2E8F0);
        View cell = v.findViewById(R.id.cell);
        cell.setBackgroundResource(p == selected ? R.drawable.bg_card_selected : R.drawable.bg_card);
        return v;
    }
}
