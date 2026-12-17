package com.lancast.phone;

import android.view.Display;
import android.view.KeyEvent;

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

    /** am start --display 仍走命令行（仅换台时发生），但输出与退出码由常驻进程直接回传。 */
    public static String startAppCommand(int displayId, String component) {
        return "am start --display " + displayId + " --windowingMode 1"
                + " --activity-new-task --activity-multiple-task -n " + component;
    }
}
