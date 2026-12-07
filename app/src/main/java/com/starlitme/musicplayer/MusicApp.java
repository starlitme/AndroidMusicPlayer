package com.starlitme.musicplayer;

import android.app.Application;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * 应用入口：任何 Activity 布局加载前应用已保存的主题模式。
 * 附加：全局未捕获异常落盘（HyperOS 设备 logcat 通道被 HKS 加密读不到，
 * 崩溃堆栈只能走本地文件——/data 用户目录 crash_log.txt，闪退后 adb pull 回来分析；
 * 正常用户无感知，文件最大保留一份旧日志）。
 */
public class MusicApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ThemeHelper.applySaved(this);
        Thread.setDefaultUncaughtExceptionHandler(new CrashLogger(this,
                Thread.getDefaultUncaughtExceptionHandler()));
    }

    /** 崩溃堆栈写入应用外部私有目录（无需权限，adb 可直接 pull） */
    private static class CrashLogger implements Thread.UncaughtExceptionHandler {

        private final android.content.Context ctx;
        private final Thread.UncaughtExceptionHandler fallback;

        CrashLogger(android.content.Context ctx, Thread.UncaughtExceptionHandler fallback) {
            this.ctx = ctx;
            this.fallback = fallback;
        }

        @Override
        public void uncaughtException(Thread t, Throwable e) {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String log = "thread=" + t.getName() + "\n"
                        + android.text.format.DateFormat.format(
                        "MM-dd HH:mm:ss", System.currentTimeMillis()) + "\n"
                        + sw + "\n----\n";
                File f = new File(ctx.getExternalFilesDir(null), "crash_log.txt");
                FileWriter w = new FileWriter(f, true);
                w.write(log);
                w.close();
            } catch (Throwable ignored) {
                // 兜底失败只能放弃（连文件都写不了的场景）
            }
            if (fallback != null) {
                fallback.uncaughtException(t, e);
            }
        }
    }
}
