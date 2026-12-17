package com.lancast.phone;

import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import moe.shizuku.server.IUserService;

/**
 * Shizuku UserService：由 app_process 以 shell(UID 2000) 或 root 身份加载的类，
 * 不是普通 App 进程。虚拟屏创建、shell 命令都在这里执行，主进程只做 UI 与控制。
 *
 * 接口范式来自 RikkaApps/Shizuku-API 官方 demo；
 * 建屏实现来自 scrcpy NewDisplayCapture 与 Mika ShellService。
 */
public class CastUserService extends IUserService.Stub {
    public CastUserService() {}

    @Override public void destroy() {
        ShellDisplay.release();
        System.exit(0);
    }

    @Override public int uid() { return android.os.Process.myUid(); }

    @Override public int createVirtualDisplay(Surface surface, int w, int h, int dpi) {
        return ShellDisplay.create(surface, w, h, dpi);
    }

    @Override public void releaseVirtualDisplay() { ShellDisplay.release(); }

    @Override public int injectInput(int displayId, int action, int keycode) {
        return ShellController.injectKey(displayId, action, keycode);
    }

    @Override public int injectTouch(int displayId, int action, int x, int y) {
        return ShellController.injectTouch(displayId, action, x, y);
    }

    @Override public int startApp(int displayId, String component) {
        String out = exec(ShellController.startAppCommand(displayId, component));
        if (out == null) return -1;
        int k = out.indexOf("__EXIT__");
        if (k < 0) return -1;
        try { return Integer.parseInt(out.substring(k + 8, out.indexOf('\n', k)).trim()); }
        catch (Exception e) { return -1; }
    }

    @Override public String exec(String command) {
        // 不新增 AIDL 方法：用一条保留命令把 shell 侧建屏诊断回传给主进程
        if ("__lancast_diag__".equals(command)) {
            return ShellDisplay.lastError()
                    + "\ntrusted=" + ShellDisplay.trusted()
                    + "\nid=" + ShellDisplay.id()
                    + "\nuid=" + android.os.Process.myUid()
                    + "\n__EXIT__0\n";
        }
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            BufferedReader er = new BufferedReader(
                    new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            sb.append("__EXIT__").append(p.waitFor()).append('\n');
            while ((line = er.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "ERR:" + e;
        }
    }
}
