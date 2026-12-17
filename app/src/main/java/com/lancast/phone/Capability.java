package com.lancast.phone;

import android.os.Build;

/**
 * 后台虚拟屏能力探测：先查过再决定给不给用户这个选项，而不是让他白点十几次。
 *
 * 事实来源（决策前查资料）：
 * - scrcpy issue「ERROR: Could not create display (virtual display)」：Android 15 起
 *   createVirtualDisplay 带 VIRTUAL_DISPLAY_FLAG_TRUSTED 需要 ADD_TRUSTED_DISPLAY 权限，
 *   shell 默认没有；root / LineageOS 补丁可用，Android 16 起部分恢复。
 * - scrcpy `NewDisplayCapture.java`：TRUSTED / OWN_DISPLAY_GROUP / ALWAYS_UNLOCKED
 *   只在 API 33+ 追加，OWN_FOCUS 在 API 34+ 追加；无 TRUSTED 时 startApp 会落到主屏。
 * - 用户真机日志：Android 17 / API 37 上「只拿到不可信公开屏」连续 19 次，Shizuku 授权补不回。
 *
 * 结论：API ≤ 34，或 shell 身份为 root 时才提供「后台虚拟屏」；其余设备从模式列表移除，
 * 避免出现一个永远失败、还要用户自己点「一键修复」的选项。
 */
public final class Capability {
    private Capability() {}

    public static boolean backgroundDisplayLikely() {
        return Build.VERSION.SDK_INT <= 34 || Privilege.uid() == 0;
    }

    public static String reason() {
        return backgroundDisplayLikely()
                ? "本系统支持 shell 可信虚拟屏"
                : "Android " + Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT
                  + " 需 ADD_TRUSTED_DISPLAY，shell 默认无此权限（scrcpy issue 已证实）";
    }
}
