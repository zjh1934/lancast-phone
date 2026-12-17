package com.lancast.phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileWriter;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 一键导出：手机运行时日志 + 最近一次从电视回传的日志，合并成一份纯文本。
 *
 * 依据 Android Developers「从共享存储空间访问文档和其他文件」「FileProvider」：
 * - ACTION_SEND + FileProvider content:// URI，临时授权，不申请任何存储权限
 * - ACTION_CREATE_DOCUMENT 作「另存为」，由系统文件选择器落盘，卸载 App 后文件仍在
 * - 只导出应用私有目录下的自建日志（不读公共 logcat，避免日志信息泄露风险）
 */
public final class LogExport {
    private LogExport() {}
    public static final int REQ_SAVE_AS = 1004;
    private static final String MIME = "text/plain";

    public static String buildText(Context c) {
        String tv = RuntimeLog.tvLog(c);
        StringBuilder s = new StringBuilder();
        s.append("########## 幻屏 LanCast 诊断日志 ##########\n");
        s.append("导出时间: ").append(stamp()).append('\n');
        s.append("用途: 把本文件整体发给开发者，可还原两端运行时链路与失败点。\n");
        s.append("说明: 配对码按上下文掩码为 ****；IP、包名、端口、时间戳、错误栈保留用于排错。\n");
        s.append("\n========== 一、手机控制端运行时日志 ==========\n");
        s.append(RuntimeLog.export());
        s.append("\n========== 二、电视接收端回传日志 ==========\n");
        if (tv == null || tv.trim().isEmpty()) {
            s.append("(未回传。排查顺序：① 电视端升到 1.7+；② 手机与电视同一 WiFi；\n");
            s.append(" ③ 手机端【设置→日志与诊断→拉取电视日志】看状态条结果；\n");
            s.append(" ④ 电视端连按两次【信息】键 / 诊断面板选「一键回传日志到手机」；\n");
            s.append(" ⑤ 1.8 起手机一连上控制通道，电视端会自动推一次日志)\n");
        } else {
            s.append(tv);
        }
        s.append("\n========== 三、链路状态快照（怎么算连上） ==========\n");
        s.append(CastState.exportBlock(c));
        s.append("\n六步明细：\n").append(LinkStatus.exportBlock(c));
        s.append("最后状态: ").append(Config.lastState(c)).append(" / ")
                .append(Config.lastDetail(c)).append('\n');
        s.append("最后步骤: ").append(Config.lastStep(c)).append('\n');
        s.append("投屏中: ").append(Config.lastState(c).equals("正在投屏")).append('\n');
        s.append("########## 日志结束 ##########\n");
        return s.toString();
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.CHINA).format(new Date());
    }

    public static File exportFile(Context c) {
        File d = new File(c.getFilesDir(), "logs/export");
        if (!d.exists() && !d.mkdirs()) d = c.getFilesDir();
        File f = new File(d, "lancast_logs_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date()) + ".txt");
        try (FileWriter w = new FileWriter(f, false)) {
            w.write(buildText(c));
        } catch (Exception e) {
            RuntimeLog.e("EXPORT", "写导出文件失败: " + e);
            return null;
        }
        RuntimeLog.event("EXPORT", "已生成导出文件 " + f.getName() + " " + f.length() + " 字节");
        return f;
    }

    /** 分享/发送：微信、邮件、文件管理器、日记 App 都能收。 */
    public static boolean share(Activity a) {
        File f = exportFile(a);
        if (f == null) return false;
        try {
            Uri u = FileProvider.getUriForFile(a, a.getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(MIME);
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.putExtra(Intent.EXTRA_SUBJECT, "幻屏 LanCast 诊断日志 " + stamp());
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            a.startActivity(Intent.createChooser(i, "导出全部日志"));
            return true;
        } catch (Exception e) {
            RuntimeLog.e("EXPORT", "分享失败: " + e);
            return false;
        }
    }

    /** 另存为：系统文件选择器，无存储权限。 */
    public static void saveAs(Activity a) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(MIME);
        i.putExtra(Intent.EXTRA_TITLE, "lancast_logs_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date()) + ".txt");
        a.startActivityForResult(i, REQ_SAVE_AS);
    }

    /** MainActivity.onActivityResult 调用；把合并文本写进用户选中的 URI。 */
    public static boolean writeTo(Context c, Uri u) {
        try (OutputStream os = c.getContentResolver().openOutputStream(u)) {
            if (os == null) return false;
            os.write(buildText(c).getBytes("UTF-8"));
            os.flush();
            RuntimeLog.event("EXPORT", "另存为成功 " + u);
            return true;
        } catch (Exception e) {
            RuntimeLog.e("EXPORT", "另存为失败 " + e);
            return false;
        }
    }
}
