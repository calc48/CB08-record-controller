package com.cb08.recordcard;

import android.content.Context;
import android.content.Intent;

/**
 * 全局未捕获异常兜底：
 * 1. 把堆栈写进日志文件（{@link LogStore}）；
 * 2. 拉起独立进程的 {@link CrashActivity} 显示友好错误页（主进程 UI 线程即使已死也能显示）；
 * 3. 结束当前进程，避免系统弹出「应用已停止」白屏。
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {

    private final Context app;
    private final Thread.UncaughtExceptionHandler previous;

    private CrashHandler(Context app) {
        this.app = app.getApplicationContext();
        this.previous = Thread.getDefaultUncaughtExceptionHandler();
    }

    public static void install(Context app) {
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler(app));
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        try {
            LogStore.append(app, "未捕获异常（线程：" + (t == null ? "?" : t.getName()) + "）", e);
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(app, CrashActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(CrashActivity.EXTRA_MESSAGE, describe(e));
            app.startActivity(i);
        } catch (Throwable ignored) {
        }
        try {
            Thread.sleep(600); // 给崩溃页一点启动时间
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        // 不在本进程继续跑（UI 线程已不可用），崩溃页在 :crash 进程里独立存活
        android.os.Process.killProcess(android.os.Process.myPid());
        System.exit(10);
    }

    private static String describe(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String m = e.getMessage();
        if (m == null || m.length() == 0) {
            m = e.getClass().getSimpleName();
        }
        if (m.length() > 200) {
            m = m.substring(0, 200) + "…";
        }
        return e.getClass().getSimpleName() + "：" + m;
    }

    /** 测试/诊断用：是否已安装 */
    public static boolean installed() {
        return Thread.getDefaultUncaughtExceptionHandler() instanceof CrashHandler;
    }
}
