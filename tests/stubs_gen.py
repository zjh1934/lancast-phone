# -*- coding: utf-8 -*-
"""Android / Shizuku / androidx / org.json 可编译替身。
缺口由 ecj 编译错误驱动收敛（W1 先建测试台再判产品代码）。"""
import os, glob, re

PKG = {
 "android.app": ["NotificationChannel"],
 "android.hardware.display": ["DisplayManager","VirtualDisplay","VirtualDisplay.Callback"],
 "android.media.projection": ["MediaProjection","MediaProjectionManager","MediaProjection.Callback"],
 "android.media": ["AudioAttributes","AudioAttributes.Builder","AudioPlaybackCaptureConfiguration","AudioPlaybackCaptureConfiguration.Builder"],
 "android.service.quicksettings": ["Tile","TileService"],
 "androidx.core.content": ["FileProvider"],
 "androidx.core.graphics": ["Insets"],
 "androidx.core.view": ["ViewCompat","WindowCompat","WindowInsetsCompat"],
 "moe.shizuku.server": ["IUserService"],
 "rikka.shizuku": ["Shizuku","Shizuku.UserServiceArgs","Shizuku.OnRequestPermissionResultListener"],
 "org.json": ["JSONObject","JSONArray","JSONException"],
 "org.xmlpull.v1": ["XmlPullParser"],
}

SIMPLE = {
"NotificationChannel": "public NotificationChannel(String id,CharSequence n,int importance){} public void setDescription(String s){} public void setSound(android.net.Uri u,android.media.AudioAttributes a){} public void enableVibration(boolean b){}",
"DisplayManager": "public VirtualDisplay createVirtualDisplay(String n,int w,int h,int d,android.view.Surface s,int f){return null;} public static final String DISPLAY_SERVICE=\"display\";",
"VirtualDisplay": "public android.view.Display getDisplay(){return null;} public void release(){} public void setSurface(android.view.Surface s){} public void resize(int w,int h,int d){} public interface Callback{void onDisplayPaused();void onDisplayResumed();void onDisplayStopped();}",
"MediaProjection": "public android.view.Surface createVirtualDisplay(String n,int w,int h,int d,int f,android.view.Surface s,android.hardware.display.VirtualDisplay.Callback cb,android.os.Handler hh){return null;} public void registerCallback(Callback c,android.os.Handler h){} public void unregisterCallback(Callback c){} public void stop(){} public static abstract class Callback{public void onStop(){} public void onCapturedContentResize(int w,int h){} public void onCapturedContentVisibilityChanged(boolean v){}}",
"MediaProjectionManager": "public android.content.Intent createScreenCaptureIntent(){return null;} public android.media.projection.MediaProjection getMediaProjection(int r,android.content.Intent i){return null;}",
"AudioAttributes": "public static class Builder{public Builder setUsage(int u){return this;} public Builder setContentType(int c){return this;} public AudioAttributes build(){return null;}} public static final int USAGE_MEDIA=1, CONTENT_TYPE_MOVIE=1;",
"AudioPlaybackCaptureConfiguration": "public static class Builder{public Builder(android.media.AudioPlaybackCaptureConfiguration c){} public Builder(){} public Builder addMatchingUsage(int u){return this;} public Builder addMatchingUid(int u){return this;} public AudioPlaybackCaptureConfiguration build(){return null;}}",
"Tile": "public void setState(int s){} public int getState(){return 1;} public void setLabel(CharSequence c){} public void setContentDescription(CharSequence c){} public void setIcon(Object i){} public void updateTile(){} public static final int STATE_ACTIVE=2,STATE_INACTIVE=1,STATE_UNAVAILABLE=0;",
"TileService": "public android.service.quicksettings.Tile getQsTile(){return null;} public void onClick(){} public void onStartListening(){} public void onStopListening(){} public void startActivityAndCollapse(android.content.Intent i){} public void showDialog(android.app.Dialog d){}",
"FileProvider": "public static android.net.Uri getUriForFile(android.content.Context c,String a,java.io.File f){return null;}",
"Insets": "public int left,top,right,bottom; public static Insets of(int l,int t,int r,int b){return null;}",
"ViewCompat": "public static androidx.core.view.WindowInsetsCompat getRootWindowInsets(android.view.View v){return null;} public static void setOnApplyWindowInsetsListener(android.view.View v,OnApplyWindowInsetsListener l){} public static void requestApplyInsets(android.view.View v){} public interface OnApplyWindowInsetsListener{androidx.core.view.WindowInsetsCompat onApplyWindowInsets(android.view.View v,androidx.core.view.WindowInsetsCompat ins);}",
"WindowCompat": "public static void setDecorFitsSystemWindows(android.view.Window w,boolean b){} public static Object getInsetsController(android.view.Window w,android.view.View v){return null;}",
"WindowInsetsCompat": "public androidx.core.graphics.Insets getInsets(int t){return null;} public static final class Builder{public Builder(){} public Builder setInsets(int t,androidx.core.graphics.Insets i){return this;} public WindowInsetsCompat build(){return null;}} public static final class Type{public static int systemBars(){return 0;} public static int displayCutout(){return 0;} public static int navigationBars(){return 0;} public static int statusBars(){return 0;} public static int ime(){return 0;} public static int systemGestures(){return 0;}}",
"IUserService": "public static abstract class Stub{public static IUserService asInterface(android.os.IBinder b){return null;}} public String exec(String cmd){return null;} public int createVirtualDisplay(android.view.Surface s,int w,int h,int d){return -1;} public void releaseVirtualDisplay(){} public int injectInput(int d,int a,int k){return -1;} public int injectTouch(int d,int a,int x,int y){return -1;} public int uid(){return -1;} public int startApp(String cmp,int d){return -1;} public void destroy(){}",
"Shizuku": "public static boolean pingBinder(){return false;} public static int checkSelfPermission(){return -1;} public static void requestPermission(int c){} public static boolean isPreV11(){return false;} public static boolean shouldShowRequestPermissionRationale(){return false;} public static void addBinderReceivedListenerSticky(OnBinderReceivedListener l){} public static void addBinderDeadListener(OnBinderDeadListener l){} public static void addRequestPermissionResultListener(OnRequestPermissionResultListener l){} public static void bindUserService(UserServiceArgs a,android.content.ServiceConnection c){} public static void unbindUserService(UserServiceArgs a,android.content.ServiceConnection c,boolean f){} public static class UserServiceArgs{public UserServiceArgs(android.content.ComponentName n){} public UserServiceArgs daemon(boolean b){return this;} public UserServiceArgs version(int v){return this;} public UserServiceArgs processNameSuffix(String s){return this;} public UserServiceArgs tag(String s){return this;} public UserServiceArgs debuggable(boolean b){return this;}} public interface OnBinderReceivedListener{void onBinderReceived();} public interface OnBinderDeadListener{void onBinderDead();} public interface OnRequestPermissionResultListener{void onRequestPermissionResult(int r,int g);}",
"JSONObject": "public JSONObject(){} public JSONObject(String s){} public JSONObject put(String k,Object v){return this;} public JSONObject put(String k,int v){return this;} public JSONObject put(String k,long v){return this;} public JSONObject put(String k,boolean v){return this;} public JSONObject put(String k,double v){return this;} public String optString(String k){return \"\";} public String optString(String k,String d){return d;} public int optInt(String k){return 0;} public int optInt(String k,int d){return d;} public long optLong(String k){return 0;} public boolean optBoolean(String k){return false;} public boolean optBoolean(String k,boolean d){return d;} public double optDouble(String k){return 0;} public boolean has(String k){return false;} public Object get(String k){return null;} public java.util.Iterator<String> keys(){return null;} public int length(){return 0;} public String toString(){return \"{}\";}",
"JSONArray": "public JSONArray(){} public JSONArray(String s){} public int length(){return 0;} public JSONObject getJSONObject(int i){return null;} public String getString(int i){return null;} public Object get(int i){return null;} public JSONArray put(Object o){return this;}",
"JSONException": "public JSONException(String s){super(s);}",
"XmlPullParser": "public interface XmlPullParser{}",
}

EXTRA = {
"android/app/Service.java.txt": "package android.app; public class Service extends android.content.ContextWrapper{public static final String NOTIFICATION_SERVICE=\"notification\"; public void onCreate(){} public int onStartCommand(android.content.Intent i,int f,int s){return 1;} public void onDestroy(){} public android.os.IBinder onBind(android.content.Intent i){return null;} public void startForeground(int id,android.app.Notification n){} public void stopForeground(boolean r){} public android.content.ComponentName startForegroundService(android.content.Intent i){return null;} public android.content.ComponentName startService(android.content.Intent i){return null;} public void stopSelf(){} public android.content.Context getApplicationContext(){return null;} public android.content.pm.PackageManager getPackageManager(){return null;} public Object getSystemService(String n){return null;} public java.io.File getFilesDir(){return null;} public android.content.SharedPreferences getSharedPreferences(String n,int m){return null;}}",
"android/app/Activity.java.txt": "package android.app; public class Activity extends android.content.ContextWrapper{public static final int RESULT_OK=-1; public void onCreate(android.os.Bundle b){} protected void onResume(){} protected void onPause(){} protected void onDestroy(){} public void setContentView(int id){} public void setContentView(android.view.View v){} public <T extends android.view.View> T findViewById(int id){return null;} public void finish(){} public void startActivity(android.content.Intent i){} public void startActivityForResult(android.content.Intent i,int r){} public void requestPermissions(String[] p,int r){} public void runOnUiThread(Runnable r){} public android.view.Window getWindow(){return null;} public android.content.ComponentName startForegroundService(android.content.Intent i){return null;} public android.content.ComponentName startService(android.content.Intent i){return null;} public android.content.pm.PackageManager getPackageManager(){return null;} public Object getSystemService(String n){return null;} public java.io.File getFilesDir(){return null;} public android.content.SharedPreferences getSharedPreferences(String n,int m){return null;} public android.view.LayoutInflater getLayoutInflater(){return null;} public boolean dispatchKeyEvent(android.view.KeyEvent e){return false;} public void onBackPressed(){} public android.content.Context getApplicationContext(){return null;} public void recreate(){}}",
"android/view/Window.java.txt": "package android.view; public class Window{public void setStatusBarColor(int c){} public void setNavigationBarColor(int c){} public void setDecorFitsSystemWindows(boolean b){} public android.view.View getDecorView(){return null;} public void setFlags(int f,int m){} public void addFlags(int f){} public void clearFlags(int f){}}",
"android/media/MediaCodec.java.txt": "package android.media; public class MediaCodec{public static final int BUFFER_FLAG_CODEC_CONFIG=2,BUFFER_FLAG_KEY_FRAME=1,INFO_OUTPUT_FORMAT_CHANGED=-2,INFO_TRY_AGAIN_LATER=-1,CONFIGURE_FLAG_ENCODE=1; public java.nio.ByteBuffer getInputBuffer(int i){return null;} public java.nio.ByteBuffer getOutputBuffer(int i){return null;} public void queueInputBuffer(int i,int o,int s,long p,int f){} public int dequeueInputBuffer(long t){return -1;} public int dequeueOutputBuffer(BufferInfo b,long t){return -1;} public void releaseOutputBuffer(int i,boolean r){} public void setParameters(android.os.Bundle b){} public void signalEndOfInputStream(){} public static class BufferInfo{public int offset,size,flags; public long presentationTimeUs;} public static class Callback{public void onInputBufferAvailable(MediaCodec c,int i){} public void onOutputBufferAvailable(MediaCodec c,int i,BufferInfo b){} public void onError(MediaCodec c,Exception e){} public void onOutputFormatChanged(MediaCodec c,MediaFormat f){}}}",
"android/content/ContextWrapper.java.txt": "package android.content; public class ContextWrapper extends Context{}",
"android/content/Context.java.txt": "package android.content; public class Context{public static final int MODE_PRIVATE=0; public static final String DISPLAY_SERVICE=\"display\", WIFI_SERVICE=\"wifi\", NOTIFICATION_SERVICE=\"notification\", MEDIA_PROJECTION_SERVICE=\"media_projection\", CONNECTIVITY_SERVICE=\"connectivity\", NSD_SERVICE=\"servicediscovery\", ACTIVITY_SERVICE=\"activity\", POWER_SERVICE=\"power\"; public Object getSystemService(String n){return null;} public android.content.pm.PackageManager getPackageManager(){return null;} public android.content.SharedPreferences getSharedPreferences(String n,int m){return null;} public java.io.File getFilesDir(){return null;} public java.io.File getCacheDir(){return null;} public android.content.Context getApplicationContext(){return null;} public android.content.ComponentName startService(Intent i){return null;} public android.content.ComponentName startForegroundService(Intent i){return null;} public void startActivity(Intent i){} public android.content.res.Resources getResources(){return null;} public String getPackageName(){return \"\";} public void registerReceiver(android.content.BroadcastReceiver r,IntentFilter f){} public void unregisterReceiver(android.content.BroadcastReceiver r){} public void sendBroadcast(Intent i){} public android.content.Intent registerReceiver(android.content.BroadcastReceiver r,android.content.IntentFilter f,int fl){return null;}}",
}

def generate(emit, r_class, WS, minimal=False):
    if minimal:
        # 用 robolectric android-all（真实 framework）时，android.* / org.json 不需要替身，
        # 否则会把真实类型检查覆盖掉；只补第三方与 androidx。
        keep = {"androidx.core.content", "androidx.core.graphics", "androidx.core.view",
                "moe.shizuku.server", "rikka.shizuku"}
        PKG_SAVE = dict(PKG); EXTRA_SAVE = dict(EXTRA)
        for k in list(PKG):
            if k not in keep: del PKG[k]
        EXTRA.clear()
    else:
        PKG_SAVE = None; EXTRA_SAVE = None
    for pkg, names in PKG.items():
        for name in names:
            if "." in name: continue  # inner class
            key = name
            body = SIMPLE.get(key, "")
            path = pkg.replace(".", "/") + "/" + name + ".java"
            if name == "JSONException":
                emit(path, "package org.json; public class JSONException extends Exception{%s}" % body)
            elif name == "IUserService":
                bits = ["public interface IUserService {",
                "  String exec(String cmd);", "  int createVirtualDisplay(android.view.Surface s,int w,int h,int d);",
                "  void releaseVirtualDisplay();", "  int injectInput(int d,int a,int k);",
                "  int injectTouch(int d,int a,int x,int y);", "  int uid();", "  int startApp(int d,String cmp);",
                "  void destroy();", "  android.os.IBinder asBinder();",
                "  public static abstract class Stub implements IUserService {",
                "    public static IUserService asInterface(android.os.IBinder b){return null;}",
                "    public android.os.IBinder asBinder(){return null;}",
                "    public abstract String exec(String cmd);",
                "    public abstract int createVirtualDisplay(android.view.Surface s,int w,int h,int d);",
                "    public abstract void releaseVirtualDisplay();",
                "    public abstract int injectInput(int d,int a,int k);",
                "    public abstract int injectTouch(int d,int a,int x,int y);",
                "    public abstract int uid();", "    public abstract int startApp(int d,String cmp);",
                "    public abstract void destroy();", "  }", "}"]
                emit(path, "package moe.shizuku.server;\n" + "\n".join(bits))
            elif name == "XmlPullParser":
                emit(path, "package org.xmlpull.v1; public interface XmlPullParser{}")
            else:
                emit(path, "package %s; public class %s{%s}" % (pkg, name, body))
    # inner-class 形态兼容：VirtualDisplay.Callback / MediaProjection.Callback / AudioAttributes.Builder 等
    # 已在 SIMPLE 里以 public static class / interface 提供
    for path, txt in EXTRA.items():
        # .txt 后缀避免与真实源码冲突
        emit(path.replace(".txt","").replace("/gen/","/gen/") if False else path[:-4], txt)
    # XmlPullParser 间接引用：用同名空接口覆盖 android.jar 缺失
    if PKG_SAVE is not None:
        PKG.update(PKG_SAVE); EXTRA.update(EXTRA_SAVE)
    r_class("lancast-phone", "com.lancast.phone")
    r_class("lancast-tv", "com.lancast.tv")
