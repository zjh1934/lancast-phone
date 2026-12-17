package com.lancast.phone;

import android.annotation.SuppressLint;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * shell(UID 2000) 进程内的 Binder 派发层。
 *
 * 对齐 scrcpy `Controller.java`（解码一条消息后派发到具体方法）与 `Device.java`
 * （通过 ServiceManager/InputManager 直接注入 KeyEvent、给事件设 displayId），
 * 以及 Shizuku 官方「传统做法每条命令都要新建进程、极慢；应通过 Binder 与 system server 交互」的说明。
 *
 * 1.x 的遥控是 `Runtime.exec("sh -c input -d N keyevent K")`：一次按键 = 一个新进程 +
 * 文本解析。现在常驻 UserService 一次绑定，按键走 Binder 注入；失败才回退命令行。
 */
public final class ShellController {
    private ShellController() {}

    // 本类由 Shizuku UserService 在 shell(UID 2000) 的 app_process 进程加载，
    // 隐藏 API 限制按调用者进程判定，不受本 APK 的 targetSdk 35 约束（同 scrcpy server）。
    // lintVitalRelease 是静态扫描，看不到运行进程，故显式抑制并留理由；
    // tests/gate.py 会校验此处抑制是否存在（W10）。
    @SuppressLint("BlockedPrivateApi")
    public static int injectKey(int displayId, int action, int keycode) {
        try {
            KeyEvent ev = new KeyEvent(action, keycode);
            if (displayId != Display.DEFAULT_DISPLAY) {
                try {
                    Method set = KeyEvent.class.getDeclaredMethod("setDisplayId", int.class);
                    set.setAccessible(true);
                    set.invoke(ev, displayId);
                } catch (Throwable ignored) {
                    return -2; // 该 ROM 无法给事件设 displayId，退回 input -d
                }
            }
            Class<?> imc = Class.forName("android.hardware.input.InputManager");
            Object im = imc.getMethod("getInstance").invoke(null);
            Method inject = imc.getMethod("injectInputEvent", KeyEvent.class, int.class);
            // INJECT_INPUT_EVENT_MODE_ASYNC = 0
            inject.invoke(im, ev, 0);
            return 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * scrcpy Device.injectTouch 的骨架：构造 MotionEvent，给事件设 displayId，
     * 再交给 InputManager.injectInputEvent(INJECT_MODE_ASYNC)。
     * 坐标是「视频像素」——由调用方按 PositionMapper 思路把 0~1 相对位置乘以 w/h。
     * 老 ROM 没有 MotionEvent.setDisplayId 时返回 -2，让上层退回 `input -d N tap`（约 91ms，
     * 比 Binder 注入慢两个数量级，仅作兜底；scrcpy 工作原理里实测过这个差值）。
     */
    @SuppressLint("BlockedPrivateApi")
    public static int injectTouch(int displayId, int action, int x, int y) {
        try {
            long now = SystemClock.uptimeMillis();
            MotionEvent ev = MotionEvent.obtain(now, now, action, x, y,
                    1.0f, 1.0f, 0, 1.0f, 1.0f, 0, 0);
            if (displayId != Display.DEFAULT_DISPLAY) {
                try {
                    Method set = MotionEvent.class.getDeclaredMethod("setDisplayId", int.class);
                    set.setAccessible(true);
                    set.invoke(ev, displayId);
                } catch (Throwable t) {
                    ev.recycle();
                    return -2;
                }
            }
            Class<?> imc = Class.forName("android.hardware.input.InputManager");
            Object im = imc.getMethod("getInstance").invoke(null);
            Method inject = imc.getMethod("injectInputEvent",
                    android.view.InputEvent.class, int.class);
            inject.invoke(im, ev, 0);
            ev.recycle();
            return 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** am start --display 仍走命令行（仅换台时发生），但输出与退出码由常驻进程直接回传。 */
    public static String startAppCommand(int displayId, String component) {
        return "am start --display " + displayId + " --windowingMode 1"
                + " --activity-new-task --activity-multiple-task -n " + component;
    }
}
