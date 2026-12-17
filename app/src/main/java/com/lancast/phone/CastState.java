package com.lancast.phone;

import android.content.Context;

import org.json.JSONObject;

/**
 * 显式投屏状态机。
 *
 * 对齐 Genymobile/scrcpy 的 AsyncProcessor/TerminationListener 骨架：
 * 一个 start(listener) / stop() / join()，异常经 onTerminated(fatalError) 上抛，
 * Server 在 finally 里统一 stop+join；不是散落 volatile 加到处 clean(tellTv=false)。
 *
 * 同时承载"可操作错误"结构（Google「撰写切实可行的错误消息」）：
 *   观察到什么 / 如何朝目标前进 / 如何获取帮助，三段分开，不从异常猜硬件原因。
 * 以及 M3 确定性进度（progress 0..1、trackColor），首页不再靠六行文字往下拉。
 */
public final class CastState {
    private CastState() {}

    public enum Phase {
        IDLE(0f, "待机"),
        CONNECTING(1 / 6f, "正在连接"),
        NEGOTIATING(2 / 6f, "正在协商"),
        STARTING(4 / 6f, "正在启动画面"),
        CASTING(1f, "正在投屏"),
        STOPPING(1f, "正在停止"),
        FAILED(1f, "失败");

        final float progress;
        final String label;
        Phase(float p, String l) { progress = p; label = l; }
    }

    /** 六步确定性进度标签，与 LinkStatus 的阶段一一对应。 */
    public static final String[] STEPS = {
        "发现电视", "控制通道", "配对校验", "视频通道", "编码器 / 共享授权", "画面上屏"
    };

    private static volatile Phase phase = Phase.IDLE;
    private static volatile String observed = "", action = "", help = "";

    public static Phase get() { return phase; }
    public static float progress() { return phase.progress; }

    public static synchronized void reset(Context c) {
        phase = Phase.IDLE; observed = ""; action = ""; help = "";
        LinkStatus.reset(c);
    }

    /** 唯一状态迁移入口：所有成功/失败/清理都经过这里，日志与 UI 读同一份事实。 */
    public static synchronized void transition(Context c, Phase p, String obs, String act, String hlp) {
        Phase prev = phase;
        phase = p;
        observed = obs == null ? "" : obs;
        action = act == null ? "" : act;
        help = hlp == null ? "" : hlp;
        RuntimeLog.event("STATE", prev + " → " + p + " | " + observed
                + (action.isEmpty() ? "" : " | 下一步=" + action));
        try {
            JSONObject j = new JSONObject()
                    .put("phase", p.name()).put("progress", p.progress)
                    .put("observed", observed).put("action", action).put("help", help)
                    .put("at", System.currentTimeMillis());
            c.getSharedPreferences("lancast_link", Context.MODE_PRIVATE)
                    .edit().putString("phase", j.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static String[] userMessage() {
        return new String[]{observed, action, help};
    }

    /** 首页状态卡：当前步 + 已完成折叠 + 进度 + 三段可操作文案。 */
    public static String summary(Context c) {
        StringBuilder b = new StringBuilder();
        b.append(phase.label);
        int done = Math.round(phase.progress * STEPS.length);
        if (phase == Phase.CASTING) b.append(" · 六步全部完成，画面在电视上");
        else if (done > 0 && phase != Phase.FAILED)
            b.append(" · 已完成 ").append(done).append("/").append(STEPS.length)
             .append("，当前：").append(STEPS[Math.min(done, STEPS.length - 1)]);
        if (!observed.isEmpty()) b.append("\n观察到：").append(observed);
        if (!action.isEmpty()) b.append("\n下一步：").append(action);
        if (!help.isEmpty()) b.append("\n需要帮助：").append(help);
        return b.toString();
    }

    public static String exportBlock(Context c) { return summary(c); }
}
