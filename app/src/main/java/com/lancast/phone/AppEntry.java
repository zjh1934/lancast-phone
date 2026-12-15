package com.lancast.phone;

import android.graphics.drawable.Drawable;

public class AppEntry {
    public final String label, pkg, component;
    public final Drawable icon;
    public AppEntry(String label, String pkg, String component, Drawable icon) {
        this.label = label; this.pkg = pkg; this.component = component; this.icon = icon;
    }
}
