package com.lancast.phone;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import moe.shizuku.server.IUserService;

/**
 * 这个类不在普通 App 进程里跑：Shizuku 会用 app_process 以 shell(UID 2000) 或 root 身份加载它。
 * 系统允许 shell 身份在指定 display 上启动任意应用，这正是「后台独立屏投屏」的关键。
 */
public class CastUserService extends IUserService.Stub {
    public CastUserService() {}

    @Override public void destroy() { System.exit(0); }

    @Override public String exec(String command) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            BufferedReader er = new BufferedReader(
                    new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            while ((line = er.readLine()) != null) sb.append(line).append('\n');
            p.waitFor();
            return sb.toString();
        } catch (Exception e) {
            return "ERR:" + e;
        }
    }
}
