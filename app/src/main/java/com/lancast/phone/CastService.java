package com.lancast.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** 前台服务：投屏期间保持进程存活 + CPU/Wi-Fi 唤醒锁，息屏后画面也不会断。 */
public class CastService extends Service {
    static final String ACTION_STOP = "com.lancast.phone.ACTION_STOP";
    private static final int NOTIF_ID = 7;
    private static final String CHANNEL = "lancast_cast";

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    static void start(Context c, String text) {
        Intent i = new Intent(c, CastService.class);
        i.putExtra("text", text);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, CastService.class));
        } catch (Throwable ignored) {
        }
    }

    static void update(Context c, String text) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, build(c, text));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            RelayClient.get(this).stopCast();
            stopSelf();
            return START_NOT_STICKY;
        }
        String text = intent != null ? intent.getStringExtra("text") : null;
        try {
            startForeground(NOTIF_ID, build(this, text));
        } catch (Throwable ignored) {
        }
        acquireLocks();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (wakeLock == null && pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lancast:cast");
                wakeLock.setReferenceCounted(false);
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(6L * 60 * 60 * 1000);
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiLock == null && wm != null) {
                int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "lancast:wifi");
                wifiLock.setReferenceCounted(false);
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private static Notification build(Context c, String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(
                        new NotificationChannel(CHANNEL, "投屏状态", NotificationManager.IMPORTANCE_LOW));
            }
        }
        int fl = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), fl);
        Intent stopIntent = new Intent(c, CastService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stop = PendingIntent.getService(c, 1, stopIntent, fl);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c);
        }
        b.setContentTitle("后台投屏中");
        b.setContentText(text != null ? text : "正在把应用投到电视");
        b.setSmallIcon(R.drawable.ic_stat);
        b.setContentIntent(open);
        b.setOngoing(true);
        b.addAction(R.drawable.ic_stat, "停止投屏", stop);
        return b.build();
    }
}
