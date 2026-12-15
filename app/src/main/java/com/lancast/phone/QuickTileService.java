package com.lancast.phone;

import android.annotation.TargetApi;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

import java.util.List;

/** 下拉快捷开关：一键开始/停止投屏，不用打开 App */
@TargetApi(24)
public class QuickTileService extends TileService {
    @Override public void onStartListening() { refresh(); }

    @Override public void onClick() {
        if (CastService.isCasting()) {
            startService(new Intent(this, CastService.class).setAction(CastService.ACTION_STOP));
        } else {
            List<Config.Recent> r = Config.recent(this);
            String host = Config.lastHost(this);
            if (host.isEmpty() || r.isEmpty()) {
                Toast.makeText(this, "先在幻屏里投过一次，才能一键启动", Toast.LENGTH_SHORT).show();
                return;
            }
            Config.Recent a = r.get(0);
            Intent i = Starter.build(this, host, Config.lastCode(this), "app",
                    a.pkg, a.label, a.component, false, null);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = CastService.isCasting();
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel(on ? "停止幻屏" : "幻屏投屏");
        t.updateTile();
    }
}
